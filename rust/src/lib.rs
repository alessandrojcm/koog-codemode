//! Code mode for Koog: a model writes one JavaScript program that calls the agent's tools, and psychoscript runs it
//! confined, with no file system, network, process or timers. The only way out of the program is `tools.<name>(args)`,
//! which calls back into the JVM through [`ToolHost`].
//!
//! Everything crosses the FFI as JSON text, so this crate knows nothing about Koog's tool types: a tool's arguments
//! are the JSON object the program passed, and its result is whatever JSON the host returns.
//!
//! For a durable program run the host journals each result with a `seq`, its place in the delivery order, and this
//! crate releases results to the program in that order (see [`Sequencer`]), so a replay observes the same order.
//! [`CodeModeRuntime::execute_durable`] also snapshots such a run every few results and resumes it from a snapshot
//! (ADR 0003), and fails a replay that stalls instead of waiting forever.

use std::collections::HashMap;
use std::future::{poll_fn, Future};
use std::pin::Pin;
use std::sync::{Arc, Mutex, MutexGuard};
use std::task::{Context, Poll, Waker};

use psychoscript::{
    Clock, Failure, FixedClock, HostError, HostFunction, HostValue, Interrupted, Json, Limits, Program, ProgramOptions,
    RunOutcome, Runtime, Snapshot, Suspender,
};

mod jvm;
mod snapshots;

use snapshots::{Envelope, RunRandom, SuspendRequest};

// The JNI scaffolding build.rs generates from this crate's exports.
include!(concat!(env!("OUT_DIR"), "/uniffi_bindgen_kotlin_jni.uniffi.rs"));

/// Why a tool call failed outside the tool itself: the host could not answer. The program sees it as a thrown `Error`
/// with `reason` as its message. A tool's own failure is a [`ToolOutcome::Failure`] instead.
// Not `message`: in Kotlin the field would clash with `Throwable.message`.
#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum ToolCallError {
    #[error("{reason}")]
    Failed { reason: String },
}

// A foreign implementation that throws something UniFFI cannot lift still has to reach the program as a failure.
impl From<uniffi::UnexpectedUniFFICallbackError> for ToolCallError {
    fn from(error: uniffi::UnexpectedUniFFICallbackError) -> Self {
        ToolCallError::Failed { reason: error.reason }
    }
}

/// What a tool call gave the program: its result as JSON, or the failure the program sees as a thrown `Error`.
#[derive(Debug, uniffi::Enum)]
pub enum ToolOutcome {
    Success { value_json: String },
    Failure { reason: String },
}

/// The host's answer to one call.
#[derive(Debug, uniffi::Record)]
pub struct ToolReply {
    /// The call's place in the run's delivery order, counted from 0 without gaps, when the host journals the run:
    /// the program then sees results strictly in `seq` order. `None` delivers the result as soon as it arrives.
    ///
    /// Each `seq` belongs to one call id; only a call key made again gets the same `seq` again. A durable run answered
    /// with a `seq` it has delivered, or with one `seq` for two calls, ends with [`Divergence::Repeated`].
    pub seq: Option<u64>,
    pub outcome: ToolOutcome,
}

/// The host side of `tools.<name>(args)`, implemented in Kotlin as a `suspend fun`.
#[uniffi::export(with_foreign)]
#[async_trait::async_trait]
pub trait ToolHost: Send + Sync {
    /// Runs tool `name` with `args_json`, a JSON object. In a durable run it may be other JSON, when the program passed
    /// something else: the host must not run the tool then, only journal the call as failed and answer with its `seq`.
    /// The program sees a `TypeError` whatever the answer's outcome. `call_key` is `<runId>:<callId>`, where `callId` counts the
    /// run's host calls in the order the program makes them.
    ///
    /// In a durable run ([`CodeModeRuntime::execute_durable`]) the same call key can arrive more than once: taking a
    /// snapshot drops the calls in flight and the resumed run makes them again. The host must answer a repeated key
    /// with the same reply, running the tool at most once (the journal does that for results it holds).
    async fn call(&self, call_key: String, name: String, args_json: String) -> Result<ToolReply, ToolCallError>;
}

/// Where a durable run's snapshots go: implemented in Kotlin over a `SnapshotStore`.
#[uniffi::export(with_foreign)]
pub trait SnapshotSink: Send + Sync {
    /// Takes a snapshot of the run after its first `delivered` results, `seq` `0` to `delivered - 1`, which the host
    /// has all journaled: a result reaches the program only after its append. Called on the thread driving the run,
    /// which waits for it, so it should only hand `bytes` on (to a coroutine, for example) and must not throw.
    /// `delivered` only grows from one call to the next.
    fn save(&self, delivered: u64, bytes: Vec<u8>);
}

/// What makes a run repeatable: the seed of `Math.random` and `crypto`, and the instant `Date.now` always reads.
#[derive(Debug, Clone, Copy, uniffi::Record)]
pub struct Determinism {
    pub seed: u64,
    pub start_epoch_ms: i64,
}

/// How a program ended: its value as JSON, or the error that ended it, with what it logged.
#[derive(Debug, uniffi::Record)]
pub struct ProgramOutcome {
    /// The program's completion value as JSON, `undefined` as `null`. Absent when the program failed.
    pub value_json: Option<String>,
    pub error: Option<ProgramError>,
    pub logs: Vec<String>,
}

#[derive(Debug, uniffi::Record)]
pub struct ProgramError {
    /// psychoscript's diagnostic kind, such as `ExecutionFailure` or `TimeoutExceeded`, `Aborted` after
    /// [`CodeModeRuntime::abort`], or `ReplayDiverged` when a durable run's replay can't go on (see [`Divergence`]).
    pub kind: String,
    pub message: String,
}

/// What a run's `timeout_ms` and `slice_ms` count: psychoscript's [`Clock`].
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum RuntimeClock {
    /// Wall-clock time from the run's start, time spent waiting for tool calls included.
    Wall,
    /// The CPU time of the threads running the program. Waiting for tool calls uses none, so waits count on the wall
    /// clock instead, up to ten times the limit: a run with a 10 s timeout may compute for 10 s, and wait on tools for
    /// up to about 100 s.
    ThreadCpu,
}

/// The limits a run runs under; `None` is no limit. Each one stops the run with its own error kind. A cap on concurrent
/// tool calls is the host's to keep: it can hold a call back before answering it.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct RuntimeLimits {
    /// The longest a run may take, counted by `clock`; past it the run fails with `TimeoutExceeded`.
    pub timeout_ms: Option<u64>,
    pub clock: RuntimeClock,
    /// The longest a run may compute without awaiting a tool call, counted by `clock` from its start or from the last
    /// tool result it received; past it the run fails with `SliceExceeded`. It bounds each stretch, not the run.
    pub slice_ms: Option<u64>,
    /// The most interpreter steps a run may take, kept across a snapshot; past it the run fails with `StepExceeded`.
    pub max_steps: Option<u64>,
    /// The most bytes the run's heap may hold; past it the run fails with `MemoryLimitExceeded`.
    pub max_heap_bytes: Option<u64>,
    /// The most tool calls a run may make, counted by call id: every call the run has made, including those a durable
    /// run replays from its journal or remakes after a snapshot. A call past it throws `ToolCallLimitExceeded` in the
    /// program without reaching the host, so it is never journaled. An uncaught refusal ends the run with that kind,
    /// unless it leaves a `for…of` or a `finally` on the way: psychoscript gives the program a host failure that a
    /// handler receives, and those are handlers too, so the run ends as an `ExecutionFailure` with the same message.
    pub max_tool_calls: Option<u64>,
}

impl RuntimeLimits {
    /// Only a wall-clock timeout of `timeout_ms`, which is what the tests use.
    #[cfg(any(test, feature = "testing"))]
    pub(crate) fn timeout(timeout_ms: Option<u64>) -> Self {
        Self {
            timeout_ms,
            clock: RuntimeClock::Wall,
            slice_ms: None,
            max_steps: None,
            max_heap_bytes: None,
            max_tool_calls: None,
        }
    }

    fn psychoscript(&self) -> Limits {
        Limits {
            timeout_ms: self.timeout_ms,
            clock: match self.clock {
                RuntimeClock::Wall => Clock::Wall,
                RuntimeClock::ThreadCpu => Clock::ThreadCpu,
            },
            slice_ms: self.slice_ms,
            max_steps: self.max_steps,
            max_heap_bytes: self.max_heap_bytes,
            ..Limits::default()
        }
    }
}

/// A snapshot to continue a durable run from: what [`SnapshotSink::save`] was given.
#[derive(Debug, uniffi::Record)]
pub struct ResumePoint {
    pub delivered: u64,
    pub bytes: Vec<u8>,
}

/// How [`CodeModeRuntime::execute_durable`] runs a durable program run.
#[derive(Debug, uniffi::Record)]
pub struct DurableOptions {
    /// How many results the run's journal held when it was claimed. Until the run has received that many, it is
    /// replaying, and runs on the thread that polls it so that a stalled replay can be told apart from one computing.
    pub journaled: u64,
    /// Take a snapshot each time this many more results have been delivered since the last one; `None` or 0, never.
    pub snapshot_every: Option<u64>,
    /// Continue from this snapshot instead of from the start, if it can be resumed here.
    pub resume: Option<ResumePoint>,
}

/// Where a durable run started.
#[derive(Debug, uniffi::Enum)]
pub enum RunStart {
    /// From the beginning of the program, with no snapshot given.
    FromStart,
    /// From the snapshot given, which had received `delivered` results.
    FromSnapshot { delivered: u64 },
    /// From the beginning, because the snapshot given can't be resumed here: written by another psychoscript build,
    /// for another program or run, damaged, or not a snapshot at all.
    SnapshotRejected { reason: String },
}

/// Why a durable run's replay can't go on. Either way the run ends with a `ReplayDiverged` error.
#[derive(Debug, uniffi::Enum)]
pub enum Divergence {
    /// The run waits for result `waiting_for` while it has no call in flight and nothing left to compute: the program
    /// never made the call the journal delivered as that result, so no result can ever reach it again.
    Stalled { waiting_for: u64 },
    /// The host answered a call with result `seq`, which the program had already received.
    Repeated { seq: u64 },
}

/// How a durable run ended, and what happened on the way.
#[derive(Debug, uniffi::Record)]
pub struct DurableOutcome {
    pub outcome: ProgramOutcome,
    pub start: RunStart,
    /// Set when the run ended because its replay diverged.
    pub divergence: Option<Divergence>,
    /// How many snapshots were handed to the sink.
    pub snapshots_taken: u64,
    /// Why snapshots that were due could not be taken, in order. The run carried on each time.
    pub snapshot_failures: Vec<String>,
}

/// The psychoscript build a snapshot this library writes is pinned to: only a library with the same build can resume
/// it. It changes with psychoscript's version and with anything its snapshots refer to by position.
#[uniffi::export]
pub fn snapshot_build() -> String {
    snapshots::build_id().to_owned()
}

/// A confined runtime whose programs see one global, `tools`, with a function per name in `tool_names`.
#[derive(uniffi::Object)]
pub struct CodeModeRuntime {
    runtime: Runtime,
    /// [`Self::runtime`] with offload off, for replays (see [`DurableOptions::journaled`]).
    in_place: Runtime,
    /// The state of `Math.random` and `crypto`, with a [`Determinism`]: snapshots carry it.
    random: Option<Arc<Mutex<u64>>>,
    abort: Abort,
    sequencers: Arc<Sequencers>,
    /// Whether a durable run waits for a suspend to be answered, which tests polling by hand wait for.
    #[cfg(any(test, feature = "testing"))]
    suspend_pending: std::sync::atomic::AtomicBool,
}

#[uniffi::export]
impl CodeModeRuntime {
    /// Every run is bounded by `limits` (see [`RuntimeLimits`]). Under [`RuntimeClock::Wall`], `timeout_ms` is
    /// wall-clock time from the run's start, time spent waiting for tool calls included; to bound only the program's
    /// own computing, use [`RuntimeClock::ThreadCpu`] (waits then count up to ten times the timeout) or `slice_ms`.
    /// The limit values must be at least 1. With `determinism`, `Math.random` and `crypto` draw from its seed and
    /// `Date.now` always reads its start time; make a runtime per run, since runs share the random stream.
    #[uniffi::constructor]
    pub fn new(
        tool_names: Vec<String>,
        host: Arc<dyn ToolHost>,
        limits: RuntimeLimits,
        determinism: Option<Determinism>,
    ) -> Arc<Self> {
        Self::make(tool_names, host, limits, determinism, true)
    }

    /// Compiles and runs `code`. Top-level `await` and `return` are allowed; a syntax error is a failed outcome, not
    /// an exception. `run_id` names the run's call keys; a random one by default. `bindings_json`, a JSON object, binds
    /// each of its entries as a read-only global of the program; `tools` wins over an entry of that name.
    pub async fn execute(&self, code: String, run_id: Option<String>, bindings_json: Option<String>) -> ProgramOutcome {
        let run_id = run_id.unwrap_or_else(new_run_id);
        let _sequencer = self.sequencers.hold(&run_id);
        let options = match program_options(&run_id, bindings_json.as_deref()) {
            Ok(options) => options,
            Err(message) => return failed("ExecutionFailure", message),
        };
        let mut program = std::pin::pin!(self.runtime.execute_async(code.as_str(), &options));
        // Dropping the program drops its pending host calls with it.
        let finished = jvm::DaemonWakes::new(poll_fn(|cx| {
            if self.abort.requested(cx.waker()) {
                return Poll::Ready(None);
            }
            program.as_mut().poll(cx).map(Some)
        }))
        .await;
        match finished {
            None => aborted(),
            Some(Ok(outcome)) => program_outcome(outcome),
            Some(Err(interrupted)) => failed("Interrupted", interrupted.to_string()),
        }
    }

    /// Runs `code` as durable program run `run_id`, whose host journals every result and answers each reply with its
    /// `seq`, or continues it from `options.resume`. `bindings_json` binds globals as in [`execute`](Self::execute); a
    /// run resumed from a snapshot has the bindings it was saved with, which the snapshot carries.
    ///
    /// - **Resuming.** A snapshot is used only if it was written by this build, for `run_id` and `code`, and is intact;
    ///   the run then starts with `delivered` results received, its turn gate at `delivered`, and the calls that were
    ///   in flight when it was taken are made again with their call keys. Otherwise the run starts from the beginning
    ///   and [`DurableOutcome::start`] says why. Either way the host answers every call from its journal or live.
    /// - **Snapshots.** Each time `snapshot_every` more results have been delivered, the run is suspended at its next
    ///   step boundary, saved, handed to `snapshots`, and resumed in place: psychoscript can't save a run without
    ///   stopping it. The calls in flight are dropped and made again (see [`ToolHost::call`]). A suspend psychoscript
    ///   refuses is recorded in [`DurableOutcome::snapshot_failures`] and the run carries on.
    /// - **Stalls.** A replay that waits for a result no call can deliver ends with [`Divergence::Stalled`], and a
    ///   result delivered twice with [`Divergence::Repeated`], instead of waiting forever.
    ///
    /// The tool functions of a durable run are idempotent, as psychoscript requires of calls in flight at a suspend.
    pub async fn execute_durable(
        &self,
        code: String,
        run_id: String,
        bindings_json: Option<String>,
        options: DurableOptions,
        snapshots: Arc<dyn SnapshotSink>,
    ) -> DurableOutcome {
        let program_options = match program_options(&run_id, bindings_json.as_deref()) {
            Ok(options) => options,
            Err(message) => {
                return DurableOutcome {
                    outcome: failed("ExecutionFailure", message),
                    start: RunStart::FromStart,
                    divergence: None,
                    snapshots_taken: 0,
                    snapshot_failures: Vec::new(),
                }
            }
        };
        let (_held, sequencer) = self.sequencers.hold_durable(&run_id);
        let every = options.snapshot_every.filter(|every| *every > 0);
        let mut run = DurableRun {
            owner: self,
            sequencer,
            journaled: options.journaled,
            every,
            sink: Arc::new(jvm::DaemonSink(snapshots)),
            program: None,
            suspender: None,
            suspending: None,
            last_snapshot: 0,
            snapshots_taken: 0,
            snapshot_failures: Vec::new(),
            in_place: false,
        };
        let start = match options.resume {
            None => RunStart::FromStart,
            Some(point) => match run.resume(&code, &run_id, &point) {
                Ok(()) => RunStart::FromSnapshot {
                    delivered: point.delivered,
                },
                Err(reason) => RunStart::SnapshotRejected { reason },
            },
        };
        if run.program.is_none() {
            let in_place = options.journaled > 0;
            let program = self.runtime_for(in_place).program(code.as_str(), &program_options);
            run.start(program, in_place);
        }
        let (outcome, divergence) = jvm::DaemonWakes::new(poll_fn(|cx| run.poll(cx))).await;
        DurableOutcome {
            outcome,
            start,
            divergence,
            snapshots_taken: run.snapshots_taken,
            snapshot_failures: std::mem::take(&mut run.snapshot_failures),
        }
    }

    /// Ends the run [`execute`](Self::execute) or [`execute_durable`](Self::execute_durable) is driving, or the next
    /// one, at once: its pending host calls are dropped and it returns an `Aborted` outcome. Cancelling the JVM
    /// coroutine that awaits `execute` does not stop the run by itself; this does.
    pub fn abort(&self) {
        self.abort.request();
    }
}

impl CodeModeRuntime {
    /// [`CodeModeRuntime::new`], choosing whether long stretches of compute move to a worker thread
    /// ([`Runtime::offload`]); `new` leaves psychoscript's default, `true`. Tests turn it off to decide exactly what a
    /// poll of the run does.
    fn make(
        tool_names: Vec<String>,
        host: Arc<dyn ToolHost>,
        limits: RuntimeLimits,
        determinism: Option<Determinism>,
        offload: bool,
    ) -> Arc<Self> {
        // A program calls the host on whichever thread runs it, often not the JVM's.
        let host: Arc<dyn ToolHost> = Arc::new(jvm::DaemonHost(host));
        let sequencers = Arc::new(Sequencers::default());
        let run_sequencers = Arc::clone(&sequencers);
        let max_calls = limits.max_tool_calls;
        let mut runtime = Runtime::make()
            // Called for each run, and again whenever psychoscript restores a run into a fresh VM.
            .globals(move |run| {
                let sequencer = run_sequencers.of(run.id());
                let idempotent = sequencer.lock().durable;
                let tools = tool_names.iter().map(|name| {
                    let host = Arc::clone(&host);
                    let function = tool_function(name.clone(), host, Arc::clone(&sequencer), idempotent, max_calls);
                    (name.clone(), HostValue::from(function))
                });
                [("tools", HostValue::object(tools))]
            })
            .limits(limits.psychoscript())
            .offload(offload);
        let mut random = None;
        if let Some(determinism) = determinism {
            // Milliseconds since 1970 are exact in an f64 for the next 285,000 years.
            let start = determinism.start_epoch_ms as f64;
            let state = Arc::new(Mutex::new(determinism.seed));
            runtime = runtime
                .random(RunRandom::new(Arc::clone(&state)))
                .clock(FixedClock::utc(start));
            random = Some(state);
        }
        // A clone shares the globals, clock and random state; only where compute runs differs.
        let in_place = runtime.clone().offload(false);
        Arc::new(Self {
            runtime,
            in_place,
            random,
            abort: Abort::default(),
            sequencers,
            #[cfg(any(test, feature = "testing"))]
            suspend_pending: std::sync::atomic::AtomicBool::new(false),
        })
    }

    fn runtime_for(&self, in_place: bool) -> &Runtime {
        if in_place {
            &self.in_place
        } else {
            &self.runtime
        }
    }

    fn random_state(&self) -> Option<u64> {
        self.random.as_ref().map(|state| *lock(state))
    }
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(std::sync::PoisonError::into_inner)
}

fn program_outcome(outcome: psychoscript::Outcome) -> ProgramOutcome {
    let logs = outcome.log_lines();
    match outcome.json() {
        Ok(value) => ProgramOutcome {
            value_json: Some(value.to_string()),
            error: None,
            logs,
        },
        Err(diagnostic) => ProgramOutcome {
            value_json: None,
            error: Some(ProgramError {
                kind: diagnostic.kind.name().to_owned(),
                message: diagnostic.message_lossy(),
            }),
            logs,
        },
    }
}

/// The options of run `run_id`, with the read-only globals `bindings_json` binds: each entry of a JSON object, as a
/// JSON value. Programs see them as psychoscript's bindings, which a program's own top-level declarations may shadow.
/// A snapshot holds them like the rest of the run's state, so a resumed run sees the same values.
fn program_options(run_id: &str, bindings_json: Option<&str>) -> Result<ProgramOptions, String> {
    let options = ProgramOptions::new().run_id(run_id.to_owned());
    let Some(json) = bindings_json else {
        return Ok(options);
    };
    match serde_json::from_str::<Json>(json) {
        Ok(Json::Object(bindings)) => Ok(options.bindings(bindings)),
        Ok(_) => Err("the host's bindings are not a JSON object".to_owned()),
        Err(error) => Err(format!("the host's bindings are not JSON: {error}")),
    }
}

fn failed(kind: &str, message: String) -> ProgramOutcome {
    ProgramOutcome {
        value_json: None,
        error: Some(ProgramError {
            kind: kind.to_owned(),
            message,
        }),
        logs: Vec::new(),
    }
}

fn aborted() -> ProgramOutcome {
    failed("Aborted", "the host aborted the run".to_owned())
}

type RunFuture = Pin<Box<dyn Future<Output = Result<RunOutcome, Interrupted>> + Send>>;

/// A durable program run being driven: the program in progress, which a snapshot replaces with its resumed self.
struct DurableRun<'a> {
    owner: &'a CodeModeRuntime,
    sequencer: Arc<Sequencer>,
    journaled: u64,
    every: Option<u64>,
    sink: Arc<dyn SnapshotSink>,
    program: Option<RunFuture>,
    suspender: Option<Suspender>,
    /// A suspend asked for and not answered yet.
    suspending: Option<SuspendRequest>,
    /// How many results the last snapshot covered, or the run started from.
    last_snapshot: u64,
    snapshots_taken: u64,
    snapshot_failures: Vec<String>,
    /// Whether the program runs on the polling thread, with no offload: then a pending poll means it waits on the
    /// host with nothing to compute, which stall detection relies on.
    in_place: bool,
}

impl DurableRun<'_> {
    /// Starts driving `program`. A durable run always has a suspender, even with snapshots off, which keeps
    /// psychoscript's round-trip test mode away from it: that mode restores a run at a host stop and returns before
    /// restarting its calls in flight, which then looks to stall detection like a run with nothing to wait for.
    fn start(&mut self, program: Program, in_place: bool) {
        self.suspender = Some(program.suspender());
        self.program = Some(Box::pin(program.run_resumable_async()));
        self.in_place = in_place;
    }

    /// Continues from `point`, or says why it can't.
    fn resume(&mut self, code: &str, run_id: &str, point: &ResumePoint) -> Result<(), String> {
        let envelope = Envelope::decode(&point.bytes)?;
        if envelope.delivered != point.delivered {
            return Err(format!(
                "the snapshot covers {} results, not the {} it was stored with",
                envelope.delivered, point.delivered
            ));
        }
        if envelope.random.is_some() != self.owner.random.is_some() {
            return Err("the snapshot's randomness does not match this runtime's".to_owned());
        }
        let state = psychoscript::from_bytes(envelope.state).map_err(|error| error.message)?;
        let header = &state.0["header"];
        if header["runId"].as_str() != Some(run_id) {
            return Err(format!("the snapshot belongs to another run, {}", header["runId"]));
        }
        if header["source"]["code"].as_str() != Some(code) {
            return Err("the snapshot was taken of another program".to_owned());
        }
        let in_place = point.delivered < self.journaled;
        let program = self
            .owner
            .runtime_for(in_place)
            .resume(&state)
            .map_err(|error| error.message)?;
        if let (Some(state), Some(random)) = (&self.owner.random, envelope.random) {
            *lock(state) = random;
        }
        self.sequencer.seed(point.delivered);
        self.last_snapshot = point.delivered;
        self.start(program, in_place);
        Ok(())
    }

    fn poll(&mut self, cx: &mut Context<'_>) -> Poll<(ProgramOutcome, Option<Divergence>)> {
        loop {
            if self.owner.abort.requested(cx.waker()) {
                return Poll::Ready((aborted(), None));
            }
            let Some(program) = self.program.as_mut() else {
                return Poll::Ready((failed("ExecutionFailure", "the run is not running".to_owned()), None));
            };
            match program.as_mut().poll(cx) {
                Poll::Ready(finished) => {
                    self.program = None;
                    self.suspending = None;
                    match finished {
                        Ok(RunOutcome::Done(outcome)) => return Poll::Ready((program_outcome(outcome), None)),
                        Ok(RunOutcome::Suspended(suspended)) => {
                            if let Err(error) = self.save_and_resume(&suspended.state) {
                                return Poll::Ready((failed("ExecutionFailure", error), None));
                            }
                        }
                        Err(interrupted) => return Poll::Ready((failed("Interrupted", interrupted.to_string()), None)),
                    }
                }
                Poll::Pending => {
                    if let Some(seq) = self.sequencer.repeated() {
                        return Poll::Ready(diverged(Divergence::Repeated { seq }));
                    }
                    if let Some(request) = &self.suspending {
                        match request.refused() {
                            // Answered by stopping the run, which the next poll returns.
                            None => return Poll::Pending,
                            Some(reason) => {
                                self.snapshot_failures.push(reason);
                                self.suspending = None;
                                // Not again until another `every` results.
                                self.last_snapshot = self.sequencer.next();
                            }
                        }
                    }
                    if self.in_place {
                        if let Some(waiting_for) = self.sequencer.stalled() {
                            return Poll::Ready(diverged(Divergence::Stalled { waiting_for }));
                        }
                    }
                    let delivered = self.sequencer.next();
                    let due = self.every.is_some_and(|every| delivered >= self.last_snapshot + every);
                    if due {
                        if let Some(suspender) = &self.suspender {
                            self.suspending = Some(SuspendRequest::send(suspender.clone(), cx.waker().clone()));
                        }
                    }
                    #[cfg(any(test, feature = "testing"))]
                    self.owner
                        .suspend_pending
                        .store(self.suspending.is_some(), std::sync::atomic::Ordering::SeqCst);
                    return Poll::Pending;
                }
            }
        }
    }

    /// Hands the suspended run's state to the sink and continues it in place.
    fn save_and_resume(&mut self, state: &Snapshot) -> Result<(), String> {
        // Nothing runs while the run is suspended, so the turn is exactly the results the state has received.
        let delivered = self.sequencer.next();
        let envelope = Envelope {
            delivered,
            random: self.owner.random_state(),
            state: &psychoscript::to_bytes(state),
        };
        self.sink.save(delivered, envelope.encode());
        self.snapshots_taken += 1;
        self.last_snapshot = delivered;
        let in_place = delivered < self.journaled;
        let program = self
            .owner
            .runtime_for(in_place)
            .resume(state)
            .map_err(|error| format!("a snapshot could not be resumed in place: {}", error.message))?;
        self.start(program, in_place);
        Ok(())
    }
}

impl Drop for DurableRun<'_> {
    /// A suspend in progress waits for the run to answer it, on a thread of its own that nothing else would ever
    /// release: let the run answer before it goes.
    fn drop(&mut self) {
        if let (Some(_), Some(program)) = (self.suspending.take(), self.program.take()) {
            snapshots::finish_in_background(program);
        }
    }
}

fn diverged(divergence: Divergence) -> (ProgramOutcome, Option<Divergence>) {
    let message = match &divergence {
        Divergence::Stalled { waiting_for } => format!(
            "the replay stalled: it waits for result {waiting_for}, but no call is in flight and the program has \
             nothing left to run"
        ),
        Divergence::Repeated { seq } => {
            format!("result {seq} was delivered again, after the program had received it")
        }
    };
    (failed("ReplayDiverged", message), Some(divergence))
}

/// An async host function: the program gets a promise, so independent calls run concurrently under `Promise.all`.
/// `idempotent` lets a run be suspended while calls to it are in flight; the resumed run makes them again.
///
/// A call whose call id is `max_calls` or more, the run's call past its `max_calls`th, throws `ToolCallLimitExceeded`
/// without reaching the host. The call id counts every host call the run made, kept across a snapshot and the same in
/// a replay, so the same number of calls run every time the run is replayed. A refusal takes no turn, so where it
/// reaches the program among the results around it depends on how those were grouped into polls, which a replay may do
/// differently. No journaled call depends on that: every call after a refused one is refused too.
///
/// A call whose argument isn't an object is refused with a `TypeError`, and the program may go on to make more calls.
/// In a durable run (`idempotent`) their call ids must not depend on the grouping, so the refusal goes through the host,
/// which journals it, and takes its turn like any other result.
fn tool_function(
    name: String,
    host: Arc<dyn ToolHost>,
    sequencer: Arc<Sequencer>,
    idempotent: bool,
    max_calls: Option<u64>,
) -> HostFunction {
    let function = HostFunction::new_async(move |args, call| {
        let name = name.clone();
        let host = Arc::clone(&host);
        let sequencer = Arc::clone(&sequencer);
        let call_key = call.key();
        async move {
            if let Some(max) = max_calls {
                if call_id(&call_key) >= max {
                    let message = format!("The program made more than {max} tool calls; tools.{name} was not called.");
                    return Err(Failure::new(TOOL_CALL_LIMIT_EXCEEDED, message).into());
                }
            }
            let (args_json, refusal) = match args.first().map(HostValue::to_json) {
                None | Some(Some(Json::Null)) => ("{}".to_owned(), None),
                Some(Some(object @ Json::Object(_))) => (object.to_string(), None),
                Some(other) => {
                    let message = format!("tools.{name} takes one object of named arguments");
                    let refusal = HostValue::from(HostError::named("TypeError", message));
                    if !idempotent {
                        return Err(refusal);
                    }
                    (other.unwrap_or(Json::Null).to_string(), Some(refusal))
                }
            };
            let in_flight = Flight::new(Arc::clone(&sequencer));
            let reply = host
                .call(call_key, name, args_json)
                .await
                .map_err(|error| HostValue::from(HostError::new(error.to_string())))?;
            drop(in_flight);
            let result = match reply.outcome {
                _ if refusal.is_some() => Err(refusal.unwrap_or_default()),
                ToolOutcome::Success { value_json } => serde_json::from_str::<Json>(&value_json)
                    .map(|value| HostValue::from_json(&value))
                    .map_err(|error| HostValue::from(HostError::new(format!("tool returned invalid JSON: {error}")))),
                ToolOutcome::Failure { reason } => Err(HostValue::from(HostError::new(reason))),
            };
            if let Some(seq) = reply.seq {
                // The last await: the poll that takes this turn also returns the result, so the run receives results
                // in exactly the order the turns are taken.
                Turn::new(sequencer, seq).await;
            }
            result
        }
    });
    if idempotent {
        function.idempotent()
    } else {
        function
    }
}

/// The diagnostic kind of a tool call refused by [`RuntimeLimits::max_tool_calls`].
const TOOL_CALL_LIMIT_EXCEEDED: &str = "ToolCallLimitExceeded";

/// The call id in a call key, `<runId>:<callId>`: the run id may hold colons, the call id never does. A key in another
/// shape counts as past any limit, so that a change to psychoscript's keys refuses calls loudly rather than letting
/// them all through.
fn call_id(call_key: &str) -> u64 {
    call_key
        .rsplit_once(':')
        .and_then(|(_, id)| id.parse().ok())
        .unwrap_or(u64::MAX)
}

/// Releases a run's results in `seq` order.
///
/// psychoscript polls the futures of the host calls that were woken since its last poll, in the order they were
/// woken, and queues the finished ones for the program in the order they finish. Two results the JVM hands back at
/// nearly the same time may wake their futures in either order, from different threads, so the order the host
/// answered in is not the order the program would see. Instead, a call's future finishes only on its turn: the poll in
/// which result `n` finishes moves the turn to `n + 1` and wakes that call, so result `n + 1` can finish no earlier
/// than in the same or a later poll, after `n` in the queue. The program therefore observes results in `seq` order.
///
/// A host that breaks [`ToolReply::seq`]'s contract can answer two calls in flight with one `seq`. Each waiting turn
/// keeps its own waker, so both are woken when their turn comes: the first takes it, and the second finds it taken,
/// as a result delivered again does. If they shared one waker, the other call would never be polled again, and its
/// program would hang, or its replay end as stalled on a later turn.
///
/// It also counts the calls waiting on the host and the results waiting for their turn, which tell a stalled replay
/// (see [`Sequencer::stalled`]).
#[derive(Default)]
struct Sequencer {
    state: Mutex<Turns>,
}

#[derive(Default)]
struct Turns {
    /// The next result to deliver: also how many results the program has received.
    next: u64,
    /// The wakers of the turns waiting, by `seq`, each with its [`Turn::id`].
    waiting: HashMap<u64, Vec<(u64, Waker)>>,
    /// How many turns were made, which numbers them.
    turns_made: u64,
    /// Host calls that have not answered yet.
    in_flight: usize,
    /// Answered calls whose result waits for its turn.
    parked: usize,
    /// Whether the run is durable, which makes its tool functions idempotent and a repeated `seq` a divergence.
    durable: bool,
    /// The first `seq` a durable run was answered with after it had been delivered.
    repeated: Option<u64>,
}

impl Sequencer {
    fn durable() -> Self {
        Self {
            state: Mutex::new(Turns {
                durable: true,
                ..Turns::default()
            }),
        }
    }

    fn lock(&self) -> MutexGuard<'_, Turns> {
        lock(&self.state)
    }

    fn next(&self) -> u64 {
        self.lock().next
    }

    /// Starts the turn at `delivered`, for a run resumed with that many results received.
    fn seed(&self, delivered: u64) {
        self.lock().next = delivered;
    }

    fn repeated(&self) -> Option<u64> {
        self.lock().repeated
    }

    /// The turn waited for, if no result can ever take it: no call is waiting on the host, and some answered call
    /// waits for a later turn. The run must also have nothing left to compute, which the caller knows: the turn can
    /// still come from a call the program has yet to make.
    fn stalled(&self) -> Option<u64> {
        let turns = self.lock();
        (turns.in_flight == 0 && turns.parked > 0).then_some(turns.next)
    }
}

/// A host call waiting on the host, counted in [`Turns::in_flight`] until it is dropped.
struct Flight(Arc<Sequencer>);

impl Flight {
    fn new(sequencer: Arc<Sequencer>) -> Self {
        sequencer.lock().in_flight += 1;
        Self(sequencer)
    }
}

impl Drop for Flight {
    fn drop(&mut self) {
        self.0.lock().in_flight -= 1;
    }
}

/// Ready when it is `seq`'s turn, taking it. Counted in [`Turns::parked`] while it waits.
struct Turn {
    sequencer: Arc<Sequencer>,
    seq: u64,
    /// Tells its waker from another turn's for the same `seq`.
    id: u64,
    parked: bool,
}

impl Turn {
    fn new(sequencer: Arc<Sequencer>, seq: u64) -> Self {
        let id = {
            let mut turns = sequencer.lock();
            turns.turns_made += 1;
            turns.turns_made
        };
        Self {
            sequencer,
            seq,
            id,
            parked: false,
        }
    }

    /// Stops counting it as parked, and forgets its waker if its turn has not woken it.
    fn unpark(&mut self, turns: &mut Turns) {
        if std::mem::take(&mut self.parked) {
            turns.parked -= 1;
            if let Some(wakers) = turns.waiting.get_mut(&self.seq) {
                wakers.retain(|(id, _)| *id != self.id);
                if wakers.is_empty() {
                    let _ = turns.waiting.remove(&self.seq);
                }
            }
        }
    }
}

impl Future for Turn {
    type Output = ();

    fn poll(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<()> {
        let this = &mut *self;
        let sequencer = Arc::clone(&this.sequencer);
        let mut turns = sequencer.lock();
        let seq = this.seq;
        if seq > turns.next {
            let wakers = turns.waiting.entry(seq).or_default();
            match wakers.iter_mut().find(|(id, _)| *id == this.id) {
                Some((_, waker)) => waker.clone_from(cx.waker()),
                None => wakers.push((this.id, cx.waker().clone())),
            }
            if !this.parked {
                this.parked = true;
                turns.parked += 1;
            }
            return Poll::Pending;
        }
        this.unpark(&mut turns);
        if seq < turns.next {
            // A durable run never delivers a result twice: hold it back and let the driver end the run. Otherwise it
            // is the host's mistake, and letting it through keeps the run from hanging.
            if turns.durable {
                let _ = turns.repeated.get_or_insert(seq);
                return Poll::Pending;
            }
            return Poll::Ready(());
        }
        turns.next += 1;
        let next = turns.next;
        // Every turn waiting for `next`: more than one only when the host gave two calls one `seq`.
        let woken = turns.waiting.remove(&next).unwrap_or_default();
        drop(turns);
        woken.into_iter().for_each(|(_, waker)| waker.wake());
        Poll::Ready(())
    }
}

impl Drop for Turn {
    fn drop(&mut self) {
        if self.parked {
            let sequencer = Arc::clone(&self.sequencer);
            let mut turns = sequencer.lock();
            self.unpark(&mut turns);
        }
    }
}

/// The [`Sequencer`] of each run in progress, by run id. A run's sequencer outlives the VM it started in: psychoscript
/// builds a run's globals again when it restores the run into a fresh VM (a resume, or its round-trip test mode), and
/// the turn must carry on where it was, not start again at 0.
#[derive(Default)]
struct Sequencers {
    runs: Mutex<HashMap<String, Arc<Sequencer>>>,
    /// How many times a run's globals were built, which tests compare with the runs they made.
    #[cfg(test)]
    built: std::sync::atomic::AtomicUsize,
}

impl Sequencers {
    fn lock(&self) -> MutexGuard<'_, HashMap<String, Arc<Sequencer>>> {
        lock(&self.runs)
    }

    /// `run_id`'s sequencer, made on first use.
    fn of(&self, run_id: &str) -> Arc<Sequencer> {
        #[cfg(test)]
        self.built.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        Arc::clone(self.lock().entry(run_id.to_owned()).or_default())
    }

    /// Keeps `run_id`'s sequencer until the guard is dropped, when the run has ended.
    fn hold<'a>(&'a self, run_id: &'a str) -> impl Drop + 'a {
        struct Held<'a>(&'a Sequencers, &'a str);
        impl Drop for Held<'_> {
            fn drop(&mut self) {
                self.0.lock().remove(self.1);
            }
        }
        Held(self, run_id)
    }

    /// A new durable sequencer for `run_id`, kept until the guard is dropped.
    fn hold_durable<'a>(&'a self, run_id: &'a str) -> (impl Drop + 'a, Arc<Sequencer>) {
        let sequencer = Arc::new(Sequencer::durable());
        let _ = self.lock().insert(run_id.to_owned(), Arc::clone(&sequencer));
        (self.hold(run_id), sequencer)
    }
}

/// A run id for a run given none: 32 hex digits, unique within the process and unlikely to repeat across processes.
fn new_run_id() -> String {
    use std::hash::{BuildHasher, Hasher};
    use std::sync::atomic::{AtomicU64, Ordering};
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    let count = COUNTER.fetch_add(1, Ordering::Relaxed);
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |elapsed| elapsed.as_nanos());
    // `RandomState` is seeded randomly per process.
    let half = |salt: u64| {
        let mut hasher = std::collections::hash_map::RandomState::new().build_hasher();
        hasher.write_u64(salt);
        hasher.write_u64(count);
        hasher.write_u128(nanos);
        hasher.finish()
    };
    format!("{:016x}{:016x}", half(1), half(2))
}

/// A request to end a run, checked each time the run is polled.
#[derive(Default)]
struct Abort {
    state: Mutex<(bool, Option<Waker>)>,
}

impl Abort {
    fn lock(&self) -> MutexGuard<'_, (bool, Option<Waker>)> {
        lock(&self.state)
    }

    fn requested(&self, waker: &Waker) -> bool {
        let mut state = self.lock();
        if !state.0 {
            state.1 = Some(waker.clone());
        }
        state.0
    }

    fn request(&self) {
        let waker = {
            let mut state = self.lock();
            state.0 = true;
            state.1.take()
        };
        if let Some(waker) = waker {
            waker.wake();
        }
    }
}

#[cfg(feature = "testing")]
pub mod testing;

#[cfg(test)]
mod delivery_order_tests;

#[cfg(test)]
mod durable_tests;

#[cfg(test)]
mod bindings_tests {
    use std::future::Future;
    use std::pin::pin;
    use std::sync::Arc;
    use std::task::{Context, Poll, Waker};

    use super::{CodeModeRuntime, ProgramOutcome, RuntimeLimits, ToolCallError, ToolHost, ToolReply};

    struct NoTools;

    #[async_trait::async_trait]
    impl ToolHost for NoTools {
        async fn call(&self, _: String, name: String, _: String) -> Result<ToolReply, ToolCallError> {
            Err(ToolCallError::Failed { reason: format!("no tool {name}") })
        }
    }

    /// Runs `code`, which calls no tool, to its end on this thread.
    fn run(code: &str, bindings: Option<&str>) -> ProgramOutcome {
        let runtime = CodeModeRuntime::make(Vec::new(), Arc::new(NoTools), RuntimeLimits::timeout(None), None, false);
        let mut execution = pin!(runtime.execute(code.to_owned(), None, bindings.map(str::to_owned)));
        let mut cx = Context::from_waker(Waker::noop());
        match execution.as_mut().poll(&mut cx) {
            Poll::Ready(outcome) => outcome,
            Poll::Pending => panic!("a program that calls no tool ends in one poll"),
        }
    }

    #[test]
    fn each_entry_of_the_bindings_is_a_read_only_global() {
        let outcome = run(
            "try { inputs = 1 } catch (e) { console.log(e.name) } return inputs.items.length + inputs.offset",
            Some(r#"{"inputs":{"items":[1,2,3],"offset":10}}"#),
        );

        assert_eq!(outcome.value_json.as_deref(), Some("13"), "{:?}", outcome.error);
        assert_eq!(outcome.logs, ["TypeError"]);
    }

    #[test]
    fn without_bindings_the_program_has_no_such_global() {
        let outcome = run("return typeof inputs", None);

        assert_eq!(outcome.value_json.as_deref(), Some(r#""undefined""#), "{:?}", outcome.error);
    }
}

#[cfg(test)]
mod call_id_tests {
    use super::call_id;

    #[test]
    fn the_call_id_is_after_the_last_colon_of_the_key() {
        assert_eq!(call_id("run:0"), 0);
        assert_eq!(call_id("session:tool-call:41"), 41);
        assert_eq!(call_id("no call id"), u64::MAX);
    }
}

#[cfg(test)]
mod sequencer_tests {
    use std::future::Future;
    use std::pin::pin;
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::sync::Arc;
    use std::task::{Context, Poll, Wake, Waker};

    use super::{Sequencer, Turn};

    #[derive(Default)]
    struct Woken(AtomicBool);

    impl Wake for Woken {
        fn wake(self: Arc<Self>) {
            self.0.store(true, Ordering::SeqCst);
        }
    }

    impl Woken {
        fn take(&self) -> bool {
            self.0.swap(false, Ordering::SeqCst)
        }
    }

    #[test]
    fn two_turns_waiting_for_the_same_seq_are_both_woken() {
        let sequencer = Arc::new(Sequencer::default());
        let (first_woken, second_woken) = (Arc::new(Woken::default()), Arc::new(Woken::default()));
        let first_waker = Waker::from(Arc::clone(&first_woken));
        let second_waker = Waker::from(Arc::clone(&second_woken));
        let mut first = pin!(Turn::new(Arc::clone(&sequencer), 1));
        let mut second = pin!(Turn::new(Arc::clone(&sequencer), 1));
        assert!(first.as_mut().poll(&mut Context::from_waker(&first_waker)).is_pending());
        assert!(second.as_mut().poll(&mut Context::from_waker(&second_waker)).is_pending());

        let mut zero = pin!(Turn::new(Arc::clone(&sequencer), 0));
        assert!(zero.as_mut().poll(&mut Context::from_waker(Waker::noop())).is_ready());

        assert!(first_woken.take() && second_woken.take(), "a turn waiting for seq 1 was never woken");
        // Outside a durable run the second is let through, so the program doesn't hang.
        assert_eq!(first.as_mut().poll(&mut Context::from_waker(&first_waker)), Poll::Ready(()));
        assert_eq!(second.as_mut().poll(&mut Context::from_waker(&second_waker)), Poll::Ready(()));
        assert_eq!(sequencer.next(), 2);
        assert!(sequencer.lock().waiting.is_empty());
    }

    #[test]
    fn a_turn_dropped_while_waiting_leaves_no_waker() {
        let sequencer = Arc::new(Sequencer::default());
        {
            let mut turn = pin!(Turn::new(Arc::clone(&sequencer), 3));
            assert!(turn.as_mut().poll(&mut Context::from_waker(Waker::noop())).is_pending());
            assert_eq!(sequencer.lock().parked, 1);
        }

        let turns = sequencer.lock();
        assert_eq!(turns.parked, 0);
        assert!(turns.waiting.is_empty());
    }
}
