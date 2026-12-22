//! `ffi/rust`'s code mode runtime as an Erlang NIF.
//!
//! A run is driven by an OS thread of its own, never by a BEAM scheduler: `start` returns at once, and everything the
//! run has to say reaches the process that started it as a message. That process answers tool calls with `reply`. If
//! it dies, the run is aborted.
//!
//! Messages, `id` being the integer given to `start`:
//! - `{:codemode_call, id, token, call_key, name, args_json}`: answer with `reply(run, token, ...)`
//! - `{:codemode_snapshot, id, delivered, bytes}`
//! - `{:codemode_done, id, done}`: the last one, always sent

use std::collections::HashMap;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};

use futures::channel::oneshot;
use futures::executor::block_on;
use koog_codemode::{
    CodeModeRuntime, Determinism, Divergence, DurableOptions, ProgramOutcome, ResumePoint,
    RunStart, RuntimeClock, RuntimeLimits, SnapshotSink, ToolCallError, ToolHost, ToolOutcome,
    ToolReply,
};
use rustler::{
    Atom, Binary, Encoder, Env, LocalPid, Monitor, NewBinary, NifMap, NifTaggedEnum, NifUnitEnum,
    OwnedEnv, Resource, ResourceArc,
};

mod atoms {
    rustler::atoms! { ok, codemode_call, codemode_snapshot, codemode_done }
}

#[derive(NifUnitEnum)]
enum ClockArg {
    Wall,
    ThreadCpu,
}

#[derive(NifMap)]
struct LimitsArg {
    timeout_ms: Option<u64>,
    clock: ClockArg,
    slice_ms: Option<u64>,
    max_steps: Option<u64>,
    max_heap_bytes: Option<u64>,
    max_tool_calls: Option<u64>,
}

#[derive(NifMap)]
struct DeterminismArg {
    seed: u64,
    start_epoch_ms: i64,
}

#[derive(NifMap)]
struct DurableArg<'a> {
    journaled: u64,
    snapshot_every: Option<u64>,
    /// `{delivered, bytes}`
    resume: Option<(u64, Binary<'a>)>,
}

#[derive(NifMap)]
struct StartArg<'a> {
    id: u64,
    code: String,
    run_id: String,
    bindings_json: Option<String>,
    tool_names: Vec<String>,
    limits: LimitsArg,
    determinism: Option<DeterminismArg>,
    durable: Option<DurableArg<'a>>,
}

#[derive(NifTaggedEnum)]
enum ReplyArg {
    Ok(String),
    Error(String),
}

#[derive(NifTaggedEnum)]
enum StartedFrom {
    Start,
    Snapshot(u64),
    SnapshotRejected(String),
}

#[derive(NifTaggedEnum)]
enum DivergenceTerm {
    Stalled(u64),
    Repeated(u64),
}

#[derive(NifMap)]
struct Done {
    value_json: Option<String>,
    /// `{kind, message}`
    error: Option<(String, String)>,
    logs: Vec<String>,
    started_from: StartedFrom,
    divergence: Option<DivergenceTerm>,
    snapshots_taken: u64,
    snapshot_failures: Vec<String>,
}

impl Done {
    fn new(outcome: ProgramOutcome) -> Self {
        Self {
            value_json: outcome.value_json,
            error: outcome.error.map(|error| (error.kind, error.message)),
            logs: outcome.logs,
            started_from: StartedFrom::Start,
            divergence: None,
            snapshots_taken: 0,
            snapshot_failures: Vec::new(),
        }
    }

    fn panicked() -> Self {
        Self {
            value_json: None,
            error: Some((
                "NativePanic".to_owned(),
                "the native runtime panicked".to_owned(),
            )),
            logs: Vec::new(),
            started_from: StartedFrom::Start,
            divergence: None,
            snapshots_taken: 0,
            snapshot_failures: Vec::new(),
        }
    }
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

/// The process that started the run. Only ever sent to from threads the BEAM doesn't manage (the run's own thread, or
/// psychoscript's worker), as `send_and_clear` requires. A failed send means it is dead, which aborts the run anyway.
#[derive(Clone, Copy)]
struct Owner {
    pid: LocalPid,
    id: u64,
}

impl Owner {
    fn send<T: Encoder>(&self, message: impl for<'a> FnOnce(Env<'a>) -> T) {
        let _ = OwnedEnv::new().send_and_clear(&self.pid, message);
    }
}

type Pending = Arc<Mutex<HashMap<u64, oneshot::Sender<ToolReply>>>>;

/// `ToolHost` over messages: each call waits for its `reply`.
struct BeamHost {
    owner: Owner,
    pending: Pending,
    next_token: AtomicU64,
}

/// Forgets a call when its future goes: answered, or dropped by a snapshot or an abort.
struct Forget(Pending, u64);

impl Drop for Forget {
    fn drop(&mut self) {
        let _ = lock(&self.0).remove(&self.1);
    }
}

#[async_trait::async_trait]
impl ToolHost for BeamHost {
    async fn call(
        &self,
        call_key: String,
        name: String,
        args_json: String,
    ) -> Result<ToolReply, ToolCallError> {
        let token = self.next_token.fetch_add(1, Ordering::Relaxed);
        let (sender, receiver) = oneshot::channel();
        lock(&self.pending).insert(token, sender);
        let _forget = Forget(Arc::clone(&self.pending), token);
        let id = self.owner.id;
        self.owner
            .send(move |_| (atoms::codemode_call(), id, token, call_key, name, args_json));
        receiver.await.map_err(|_| ToolCallError::Failed {
            reason: "the call was dropped".to_owned(),
        })
    }
}

struct BeamSink(Owner);

impl SnapshotSink for BeamSink {
    fn save(&self, delivered: u64, bytes: Vec<u8>) {
        let id = self.0.id;
        let _ = OwnedEnv::new().send_and_clear(&self.0.pid, |env| {
            let mut binary = NewBinary::new(env, bytes.len());
            binary.as_mut_slice().copy_from_slice(&bytes);
            (
                atoms::codemode_snapshot(),
                id,
                delivered,
                Binary::from(binary),
            )
                .encode(env)
        });
    }
}

/// Runs whose thread has not finished.
static ACTIVE: AtomicUsize = AtomicUsize::new(0);

struct Run {
    /// Rustler catches a NIF's panics and wants what the NIF touched to be sound after one. `ffi/rust` takes its locks
    /// whether or not they are poisoned, and `abort`, all that is called through this, only sets a flag and wakes.
    runtime: AssertUnwindSafe<Arc<CodeModeRuntime>>,
    pending: Pending,
}

#[rustler::resource_impl]
impl Resource for Run {
    const IMPLEMENTS_DOWN: bool = true;

    fn down<'a>(&'a self, _env: Env<'a>, _pid: LocalPid, _monitor: Monitor) {
        self.runtime.abort();
    }
}

// Dirty, since it copies the program and a snapshot and starts a thread.
#[rustler::nif(schedule = "DirtyCpu")]
fn start<'a>(env: Env<'a>, arg: StartArg<'a>) -> Result<ResourceArc<Run>, String> {
    let owner = Owner {
        pid: env.pid(),
        id: arg.id,
    };
    let pending = Pending::default();
    let host = Arc::new(BeamHost {
        owner,
        pending: Arc::clone(&pending),
        next_token: AtomicU64::new(0),
    });
    let limits = RuntimeLimits {
        timeout_ms: arg.limits.timeout_ms,
        clock: match arg.limits.clock {
            ClockArg::Wall => RuntimeClock::Wall,
            ClockArg::ThreadCpu => RuntimeClock::ThreadCpu,
        },
        slice_ms: arg.limits.slice_ms,
        max_steps: arg.limits.max_steps,
        max_heap_bytes: arg.limits.max_heap_bytes,
        max_tool_calls: arg.limits.max_tool_calls,
    };
    let determinism = arg.determinism.map(|determinism| Determinism {
        seed: determinism.seed,
        start_epoch_ms: determinism.start_epoch_ms,
    });
    let runtime = CodeModeRuntime::new(arg.tool_names, host, limits, determinism);
    let run = ResourceArc::new(Run {
        runtime: AssertUnwindSafe(Arc::clone(&runtime)),
        pending,
    });
    if env.monitor(&run, &owner.pid).is_none() {
        return Err("the owner is not alive".to_owned());
    }

    let durable = arg.durable.map(|durable| DurableOptions {
        journaled: durable.journaled,
        snapshot_every: durable.snapshot_every,
        resume: durable.resume.map(|(delivered, bytes)| ResumePoint {
            delivered,
            bytes: bytes.as_slice().to_vec(),
        }),
    });
    let (code, run_id, bindings) = (arg.code, arg.run_id, arg.bindings_json);
    // Held by the thread: a resource collected before its run ends would take the monitor on the owner with it.
    let held = run.clone();
    ACTIVE.fetch_add(1, Ordering::SeqCst);
    std::thread::Builder::new()
        .name("codemode-run".to_owned())
        .spawn(move || {
            let done = catch_unwind(AssertUnwindSafe(|| match durable {
                None => Done::new(block_on(runtime.execute(code, Some(run_id), bindings))),
                Some(options) => {
                    let sink = Arc::new(BeamSink(owner));
                    let run =
                        block_on(runtime.execute_durable(code, run_id, bindings, options, sink));
                    Done {
                        started_from: match run.start {
                            RunStart::FromStart => StartedFrom::Start,
                            RunStart::FromSnapshot { delivered } => {
                                StartedFrom::Snapshot(delivered)
                            }
                            RunStart::SnapshotRejected { reason } => {
                                StartedFrom::SnapshotRejected(reason)
                            }
                        },
                        divergence: run.divergence.map(|divergence| match divergence {
                            Divergence::Stalled { waiting_for } => {
                                DivergenceTerm::Stalled(waiting_for)
                            }
                            Divergence::Repeated { seq } => DivergenceTerm::Repeated(seq),
                        }),
                        snapshots_taken: run.snapshots_taken,
                        snapshot_failures: run.snapshot_failures,
                        ..Done::new(run.outcome)
                    }
                }
            }))
            .unwrap_or_else(|_| Done::panicked());
            owner.send(move |_| (atoms::codemode_done(), owner.id, done));
            drop(held);
            ACTIVE.fetch_sub(1, Ordering::SeqCst);
        })
        .map_err(|error| {
            ACTIVE.fetch_sub(1, Ordering::SeqCst);
            format!("no thread to run the program on: {error}")
        })?;
    Ok(run)
}

/// Answers call `token`. False if nothing waits for it any more: a snapshot dropped the call (the resumed run makes it
/// again under a new token), or the run ended.
#[rustler::nif]
fn reply(run: ResourceArc<Run>, token: u64, seq: Option<u64>, result: ReplyArg) -> bool {
    let sender = lock(&run.pending).remove(&token);
    let outcome = match result {
        ReplyArg::Ok(value_json) => ToolOutcome::Success { value_json },
        ReplyArg::Error(reason) => ToolOutcome::Failure { reason },
    };
    sender.is_some_and(|sender| sender.send(ToolReply { seq, outcome }).is_ok())
}

#[rustler::nif]
fn abort(run: ResourceArc<Run>) -> Atom {
    run.runtime.abort();
    atoms::ok()
}

#[rustler::nif]
fn active_runs() -> usize {
    ACTIVE.load(Ordering::SeqCst)
}

/// The first call reads it from a saved session, hence dirty.
#[rustler::nif(schedule = "DirtyCpu")]
fn snapshot_build() -> String {
    koog_codemode::snapshot_build()
}

rustler::init!("Elixir.Codemode.Native");
