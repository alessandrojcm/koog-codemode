//! Tests of durable runs ([`CodeModeRuntime::execute_durable`]): snapshots, resuming from them, and replays that stall.
//!
//! Each test polls the run by hand, as `delivery_order_tests` does, against a [`JournalHost`] that behaves as the
//! Kotlin journal does: a call whose key is journaled gets its recorded result and `seq` at once, any other runs live
//! once the test releases it and is appended with the next `seq`, and a call key made again (after a snapshot) gets the
//! reply it got the first time. A crash is the test dropping the run; a recovery is a new runtime and host over the
//! same journal, given the last snapshot the crashed run saved.

use std::collections::{HashMap, HashSet};
use std::future::{poll_fn, Future};
use std::pin::{pin, Pin};
use std::sync::atomic::Ordering;
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::task::{Context, Poll, Waker};
use std::time::{Duration, Instant};

use super::snapshots::Envelope;
use super::{
    CodeModeRuntime, Determinism, Divergence, DurableOptions, DurableOutcome, ResumePoint, RunStart, RuntimeLimits,
    SnapshotSink, ToolCallError, ToolHost, ToolOutcome, ToolReply,
};

const RUN_ID: &str = "run";

/// As in `delivery_order_tests`: the timer it arms never fires here.
const TIMEOUT_MS: Option<u64> = Some(10_000);

const DETERMINISM: Determinism = Determinism {
    seed: 42,
    start_epoch_ms: 1_700_000_000_000,
};

/// How long to wait for a suspend to be answered before calling the test broken.
const SUSPEND_DEADLINE: Duration = Duration::from_secs(10);

#[derive(Clone, Debug)]
struct Record {
    call_id: u64,
    tool: String,
    args: String,
    outcome: Result<String, String>,
}

/// A journal shared by the processes of one test: records in `seq` order.
type Journal = Arc<Mutex<Vec<Record>>>;

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

/// One process's journaling host over a shared journal. `echo({ v })` returns `v`; `fail({ v })` fails with it.
struct JournalHost {
    journal: Journal,
    /// The journal as this process claimed it: the calls it replays, with their `seq`.
    replayed: HashMap<u64, (u64, Record)>,
    state: Mutex<HostState>,
}

#[derive(Default)]
struct HostState {
    /// Every call the host was asked to make, as `<callId> <tool> <args>`, in order: replayed and repeated ones too.
    calls: Vec<String>,
    /// The call ids that ran live, each once.
    ran: Vec<u64>,
    released: HashSet<u64>,
    release_all: bool,
    waiting: HashMap<u64, Vec<Waker>>,
    /// What this process appended, by call id, to answer a call made again after a snapshot.
    appended: HashMap<u64, (u64, Result<String, String>)>,
}

impl JournalHost {
    fn new(journal: &Journal) -> Arc<Self> {
        let replayed = lock(journal)
            .iter()
            .enumerate()
            .map(|(seq, record)| (record.call_id, (seq as u64, record.clone())))
            .collect();
        Arc::new(Self {
            journal: Arc::clone(journal),
            replayed,
            state: Mutex::default(),
        })
    }

    /// A host whose live calls finish as soon as they are made, answering from another thread.
    fn eager(journal: &Journal) -> Arc<Self> {
        let host = Self::new(journal);
        host.lock().release_all = true;
        host
    }

    fn lock(&self) -> MutexGuard<'_, HostState> {
        lock(&self.state)
    }

    fn release(&self, ids: &[u64]) {
        for id in ids {
            let wakers = {
                let mut state = self.lock();
                state.released.insert(*id);
                state.waiting.remove(id).unwrap_or_default()
            };
            wakers.into_iter().for_each(Waker::wake);
        }
    }

    fn calls(&self) -> Vec<String> {
        self.lock().calls.clone()
    }

    fn call_ids(&self) -> Vec<u64> {
        self.calls()
            .iter()
            .map(|call| call.split(' ').next().and_then(|id| id.parse().ok()).expect("a call id"))
            .collect()
    }

    fn ran(&self) -> Vec<u64> {
        self.lock().ran.clone()
    }
}

/// Finishes once another thread has woken it, as a reply from the JVM does.
async fn hop_threads() {
    let done = Arc::new(std::sync::atomic::AtomicBool::new(false));
    poll_fn(|cx| {
        if done.load(Ordering::SeqCst) {
            return Poll::Ready(());
        }
        let (done, waker) = (Arc::clone(&done), cx.waker().clone());
        std::thread::spawn(move || {
            done.store(true, Ordering::SeqCst);
            waker.wake();
        });
        Poll::Pending
    })
    .await;
}

fn reply(seq: u64, outcome: &Result<String, String>) -> ToolReply {
    ToolReply {
        seq: Some(seq),
        outcome: match outcome {
            Ok(value_json) => ToolOutcome::Success {
                value_json: value_json.clone(),
            },
            Err(reason) => ToolOutcome::Failure { reason: reason.clone() },
        },
    }
}

#[async_trait::async_trait]
impl ToolHost for JournalHost {
    async fn call(&self, call_key: String, name: String, args_json: String) -> Result<ToolReply, ToolCallError> {
        let id: u64 = call_key
            .strip_prefix(&format!("{RUN_ID}:"))
            .and_then(|id| id.parse().ok())
            .unwrap_or_else(|| panic!("unexpected call key {call_key}"));
        self.lock().calls.push(format!("{id} {name} {args_json}"));
        if let Some((seq, record)) = self.replayed.get(&id) {
            if record.tool != name || record.args != args_json {
                return Err(ToolCallError::Failed {
                    reason: format!("call {id} diverged from the journal"),
                });
            }
            return Ok(reply(*seq, &record.outcome));
        }
        if self.lock().release_all {
            hop_threads().await;
        }
        poll_fn(|cx| {
            let mut state = self.lock();
            if state.release_all || state.released.contains(&id) {
                Poll::Ready(())
            } else {
                state.waiting.entry(id).or_default().push(cx.waker().clone());
                Poll::Pending
            }
        })
        .await;
        let mut state = self.lock();
        if let Some((seq, outcome)) = state.appended.get(&id) {
            return Ok(reply(*seq, outcome));
        }
        let args: serde_json::Value = serde_json::from_str(&args_json).expect("arguments are JSON");
        let value = &args["v"];
        let outcome = if name == "fail" {
            Err(value.as_str().map_or_else(|| value.to_string(), str::to_owned))
        } else {
            Ok(value.to_string())
        };
        let mut journal = lock(&self.journal);
        let seq = journal.len() as u64;
        journal.push(Record {
            call_id: id,
            tool: name,
            args: args_json,
            outcome: outcome.clone(),
        });
        let _ = state.appended.insert(id, (seq, outcome.clone()));
        state.ran.push(id);
        Ok(reply(seq, &outcome))
    }
}

/// Keeps every snapshot it is given, in order.
#[derive(Default)]
struct Snapshots {
    saved: Mutex<Vec<ResumePoint>>,
}

impl SnapshotSink for Snapshots {
    fn save(&self, delivered: u64, bytes: Vec<u8>) {
        lock(&self.saved).push(ResumePoint { delivered, bytes });
    }
}

impl Snapshots {
    fn delivered(&self) -> Vec<u64> {
        lock(&self.saved).iter().map(|point| point.delivered).collect()
    }

    fn last(&self) -> ResumePoint {
        let saved = lock(&self.saved);
        let point = saved.last().expect("a snapshot");
        ResumePoint {
            delivered: point.delivered,
            bytes: point.bytes.clone(),
        }
    }
}

/// One process of a test: a runtime per run, as `CodeModeTool` makes, its host and its snapshots.
struct Process {
    runtime: Arc<CodeModeRuntime>,
    host: Arc<JournalHost>,
    snapshots: Arc<Snapshots>,
}

impl Process {
    fn new(host: Arc<JournalHost>, offload: bool) -> Self {
        let tools = vec!["echo".to_owned(), "fail".to_owned()];
        let limits = RuntimeLimits::timeout(TIMEOUT_MS);
        let runtime = CodeModeRuntime::make(tools, host.clone(), limits, Some(DETERMINISM), offload);
        Self {
            runtime,
            host,
            snapshots: Arc::default(),
        }
    }

    fn options(&self, snapshot_every: Option<u64>, resume: Option<ResumePoint>) -> DurableOptions {
        DurableOptions {
            journaled: lock(&self.host.journal).len() as u64,
            snapshot_every,
            resume,
        }
    }

    /// Runs `program`, releasing each of `batches` before one poll, and returns how it ended; `None` if it still waits
    /// after the last batch, when it is dropped: a crash.
    fn run(&self, program: &str, options: DurableOptions, batches: &[Vec<u64>]) -> Option<DurableOutcome> {
        self.run_with(program, None, options, batches)
    }

    /// [`Self::run`], with the program's globals bound from `bindings`, a JSON object.
    fn run_with(
        &self,
        program: &str,
        bindings: Option<&str>,
        options: DurableOptions,
        batches: &[Vec<u64>],
    ) -> Option<DurableOutcome> {
        let wakes = Arc::new(Wakes::default());
        let waker = Waker::from(Arc::clone(&wakes));
        let mut cx = Context::from_waker(&waker);
        let sink: Arc<dyn SnapshotSink> = self.snapshots.clone();
        let mut run = pin!(self
            .runtime
            .execute_durable(program.to_owned(), RUN_ID.to_owned(), bindings.map(str::to_owned), options, sink));
        let mut outcome = self.settle(&mut run, &wakes, &mut cx);
        for batch in batches {
            if outcome.is_some() {
                break;
            }
            self.host.release(batch);
            outcome = self.settle(&mut run, &wakes, &mut cx);
        }
        outcome
    }

    /// Polls the run until it ends or waits on the host with no suspend to wait for.
    fn settle<F: Future<Output = DurableOutcome>>(
        &self,
        run: &mut Pin<&mut F>,
        wakes: &Wakes,
        cx: &mut Context<'_>,
    ) -> Option<DurableOutcome> {
        loop {
            let _ = wakes.take();
            if let Poll::Ready(outcome) = run.as_mut().poll(cx) {
                return Some(outcome);
            }
            if wakes.take() {
                continue;
            }
            if self.runtime.suspend_pending.load(Ordering::SeqCst) {
                assert!(wakes.wait(SUSPEND_DEADLINE), "a suspend was never answered");
                continue;
            }
            return None;
        }
    }
}

#[derive(Default)]
struct Wakes {
    woken: Mutex<bool>,
    changed: std::sync::Condvar,
}

impl std::task::Wake for Wakes {
    fn wake(self: Arc<Self>) {
        self.wake_by_ref();
    }

    fn wake_by_ref(self: &Arc<Self>) {
        *lock(&self.woken) = true;
        self.changed.notify_all();
    }
}

impl Wakes {
    fn take(&self) -> bool {
        std::mem::take(&mut *lock(&self.woken))
    }

    fn wait(&self, timeout: Duration) -> bool {
        let woken = lock(&self.woken);
        let (mut woken, _) = self
            .changed
            .wait_timeout_while(woken, timeout, |woken| !*woken)
            .unwrap_or_else(PoisonError::into_inner);
        std::mem::take(&mut *woken)
    }
}

fn one_per_poll(ids: &[u64]) -> Vec<Vec<u64>> {
    ids.iter().map(|id| vec![*id]).collect()
}

fn value(outcome: &DurableOutcome) -> serde_json::Value {
    let json = outcome
        .outcome
        .value_json
        .as_deref()
        .unwrap_or_else(|| panic!("no value: {:?}", outcome.outcome.error));
    serde_json::from_str(json).expect("JSON")
}

fn new_journal() -> Journal {
    Arc::default()
}

/// Five calls one after another, with `Math.random` drawn between them: a resumed run that drew again from the seed
/// would show other numbers.
const SEQUENTIAL: &str = r#"
    const out = []
    for (const v of ["a", "b", "c", "d", "e"]) {
      out.push(await tools.echo({ v }), Math.floor(Math.random() * 1e9))
    }
    console.log("done", out.length)
    return out
    "#;

fn uninterrupted(program: &str, order: &[u64]) -> DurableOutcome {
    let process = Process::new(JournalHost::new(&new_journal()), false);
    process
        .run(program, process.options(None, None), &one_per_poll(order))
        .expect("the run ends")
}

// ---------- Snapshots are taken, and resumed from ----------

#[test]
fn a_snapshot_is_taken_every_so_many_results_and_the_run_goes_on() {
    let process = Process::new(JournalHost::new(&new_journal()), false);

    let outcome = process
        .run(SEQUENTIAL, process.options(Some(2), None), &one_per_poll(&[0, 1, 2, 3, 4]))
        .expect("the run ends");

    assert_eq!(value(&outcome), value(&uninterrupted(SEQUENTIAL, &[0, 1, 2, 3, 4])));
    assert_eq!(outcome.outcome.logs, ["done 10"]);
    assert_eq!(process.snapshots.delivered(), [2, 4]);
    assert_eq!(outcome.snapshots_taken, 2);
    assert!(outcome.snapshot_failures.is_empty(), "{:?}", outcome.snapshot_failures);
    // Each call in flight at a snapshot was made again, and ran once.
    assert_eq!(process.host.ran(), [0, 1, 2, 3, 4]);
    assert_eq!(process.host.call_ids(), [0, 1, 2, 2, 3, 4, 4]);
}

#[test]
fn a_crash_after_a_snapshot_resumes_from_it_without_replaying_what_it_covers() {
    let journal = new_journal();
    let first = Process::new(JournalHost::new(&journal), false);
    // a and b, a snapshot with c in flight, then c is journaled and the run dies waiting for d.
    let crashed = first.run(SEQUENTIAL, first.options(Some(2), None), &one_per_poll(&[0, 1, 2]));
    assert!(crashed.is_none());
    assert_eq!(first.snapshots.delivered(), [2]);
    assert_eq!(lock(&journal).len(), 3);

    let second = Process::new(JournalHost::new(&journal), false);
    let resumed = second
        .run(SEQUENTIAL, second.options(None, Some(first.snapshots.last())), &one_per_poll(&[3, 4]))
        .expect("the run ends");

    assert!(matches!(resumed.start, RunStart::FromSnapshot { delivered: 2 }), "{:?}", resumed.start);
    assert_eq!(value(&resumed), value(&uninterrupted(SEQUENTIAL, &[0, 1, 2, 3, 4])));
    assert_eq!(resumed.outcome.logs, ["done 10"]);
    // The calls the snapshot covers were never made again; c, in flight at the snapshot, was answered by the journal.
    assert_eq!(second.host.call_ids(), [2, 3, 4]);
    assert_eq!(second.host.ran(), [3, 4]);
}

#[test]
fn bindings_are_globals_of_the_program_and_a_snapshot_keeps_them() {
    let program = r#"
        const out = []
        for (const v of inputs.items) out.push(await tools.echo({ v }))
        return { out, label: inputs.label }
        "#;
    let bindings = r#"{"inputs":{"items":["a","b","c","d"],"label":"first"}}"#;
    let journal = new_journal();
    let first = Process::new(JournalHost::new(&journal), false);
    let crashed = first.run_with(program, Some(bindings), first.options(Some(2), None), &one_per_poll(&[0, 1, 2]));
    assert!(crashed.is_none());
    assert_eq!(first.snapshots.delivered(), [2]);

    // Resumed with other bindings: the snapshot's own win, as the run had already read them.
    let second = Process::new(JournalHost::new(&journal), false);
    let other = r#"{"inputs":{"items":[],"label":"second"}}"#;
    let resumed = second
        .run_with(program, Some(other), second.options(None, Some(first.snapshots.last())), &one_per_poll(&[3]))
        .expect("the run ends");

    assert!(matches!(resumed.start, RunStart::FromSnapshot { delivered: 2 }), "{:?}", resumed.start);
    assert_eq!(value(&resumed), serde_json::json!({ "out": ["a", "b", "c", "d"], "label": "first" }));
}

#[test]
fn bindings_that_are_not_a_json_object_fail_the_run() {
    let process = Process::new(JournalHost::new(&new_journal()), false);

    let outcome = process
        .run_with("return 1", Some("[1]"), process.options(None, None), &[])
        .expect("the run ends");

    let error = outcome.outcome.error.expect("an error");
    assert_eq!(error.kind, "ExecutionFailure");
    assert_eq!(error.message, "the host's bindings are not a JSON object");
}

#[test]
fn a_call_in_flight_at_the_snapshot_and_never_journaled_runs_live_after_resume() {
    let journal = new_journal();
    let first = Process::new(JournalHost::new(&journal), false);
    // The run dies right after the snapshot at 2, with c in flight and not journaled.
    assert!(first
        .run(SEQUENTIAL, first.options(Some(2), None), &one_per_poll(&[0, 1]))
        .is_none());
    assert_eq!(first.snapshots.delivered(), [2]);
    assert_eq!(first.host.ran(), [0, 1]);

    let second = Process::new(JournalHost::new(&journal), false);
    let resumed = second
        .run(SEQUENTIAL, second.options(None, Some(first.snapshots.last())), &one_per_poll(&[2, 3, 4]))
        .expect("the run ends");

    assert_eq!(value(&resumed), value(&uninterrupted(SEQUENTIAL, &[0, 1, 2, 3, 4])));
    assert_eq!(second.host.call_ids(), [2, 3, 4]);
    assert_eq!(second.host.ran(), [2, 3, 4]);
}

/// Four calls in parallel; the program returns the order their results reached it in.
const ARRIVAL: &str = r#"
    const order = []
    await Promise.all([0, 1, 2, 3].map((i) => tools.echo({ v: i }).then((v) => order.push(v))))
    return order
    "#;

#[test]
fn results_waiting_for_their_turn_at_a_snapshot_keep_their_order_after_resume() {
    let journal = new_journal();
    let first = Process::new(JournalHost::new(&journal), false);
    // 2 then 0 arrive, a snapshot after each; then 3, and the run dies with 1 in flight.
    assert!(first
        .run(ARRIVAL, first.options(Some(1), None), &one_per_poll(&[2, 0, 3]))
        .is_none());
    assert_eq!(first.snapshots.delivered(), [1, 2, 3]);

    // From the snapshot after one result, the journal answers 0 and 3 at once, ahead of their turns, and 1 runs live.
    let earliest = {
        let saved = lock(&first.snapshots.saved);
        ResumePoint {
            delivered: saved[0].delivered,
            bytes: saved[0].bytes.clone(),
        }
    };
    let second = Process::new(JournalHost::new(&journal), false);
    let resumed = second
        .run(ARRIVAL, second.options(None, Some(earliest)), &[vec![1]])
        .expect("the run ends");

    assert!(matches!(resumed.start, RunStart::FromSnapshot { delivered: 1 }), "{:?}", resumed.start);
    assert_eq!(value(&resumed), serde_json::json!([2, 0, 3, 1]));
    assert_eq!(second.host.ran(), [1]);
    let mut made_again = second.host.call_ids();
    made_again.sort_unstable();
    assert_eq!(made_again, [0, 1, 3], "the calls in flight at the snapshot, and nothing else");
}

#[test]
fn snapshots_during_offloaded_compute_keep_the_result() {
    let program = r#"
        const spin = (n) => { let s = 0; for (let i = 0; i < n; i++) s = (s + i * 7) % 1000003; return s }
        const out = []
        for (let i = 0; i < 6; i++) out.push(await tools.echo({ v: i + spin(100000) }))
        return out
        "#;
    let reference = uninterrupted(program, &[0, 1, 2, 3, 4, 5]);
    let process = Process::new(JournalHost::eager(&new_journal()), true);

    let wakes = Arc::new(Wakes::default());
    let waker = Waker::from(Arc::clone(&wakes));
    let mut cx = Context::from_waker(&waker);
    let sink: Arc<dyn SnapshotSink> = process.snapshots.clone();
    let mut run = pin!(process.runtime.execute_durable(
        program.to_owned(),
        RUN_ID.to_owned(),
        None,
        process.options(Some(1), None),
        sink
    ));
    let deadline = Instant::now() + SUSPEND_DEADLINE;
    let outcome = loop {
        if let Poll::Ready(outcome) = run.as_mut().poll(&mut cx) {
            break outcome;
        }
        assert!(wakes.wait(deadline - Instant::now()), "the run stopped making progress");
    };

    assert_eq!(value(&outcome), value(&reference));
    // Which counts get one depends on whether a reply beats the run to its next wait.
    let delivered = process.snapshots.delivered();
    assert!(!delivered.is_empty() && delivered.windows(2).all(|pair| pair[0] < pair[1]), "{delivered:?}");
    assert_eq!(outcome.snapshots_taken, delivered.len() as u64);
}

// ---------- Snapshots that can't be used ----------

/// Runs [`SEQUENTIAL`] to a crash with a snapshot after 2 results and 3 journaled, then recovers from `bytes(snapshot)`.
fn recover_from(bytes: impl FnOnce(Vec<u8>) -> Vec<u8>) -> (DurableOutcome, Process) {
    let journal = new_journal();
    let first = Process::new(JournalHost::new(&journal), false);
    assert!(first
        .run(SEQUENTIAL, first.options(Some(2), None), &one_per_poll(&[0, 1, 2]))
        .is_none());
    let snapshot = first.snapshots.last();
    let point = ResumePoint {
        delivered: snapshot.delivered,
        bytes: bytes(snapshot.bytes),
    };
    let second = Process::new(JournalHost::new(&journal), false);
    let outcome = second
        .run(SEQUENTIAL, second.options(None, Some(point)), &one_per_poll(&[3, 4]))
        .expect("the run ends");
    (outcome, second)
}

fn assert_replayed_from_the_start(outcome: &DurableOutcome, process: &Process, reason: &str) {
    let RunStart::SnapshotRejected { reason: rejected } = &outcome.start else {
        panic!("the snapshot was not rejected: {:?}", outcome.start);
    };
    assert!(rejected.contains(reason), "{rejected}");
    assert_eq!(value(outcome), value(&uninterrupted(SEQUENTIAL, &[0, 1, 2, 3, 4])));
    assert_eq!(process.host.call_ids(), [0, 1, 2, 3, 4]);
    assert_eq!(process.host.ran(), [3, 4]);
}

/// The JSON of psychoscript's state in `bytes`, changed by `edit`, put back.
fn edit_state(bytes: &[u8], edit: impl FnOnce(&mut serde_json::Value)) -> Vec<u8> {
    let envelope = Envelope::decode(bytes).expect("an envelope");
    let mut state: serde_json::Value = serde_json::from_slice(envelope.state).expect("JSON");
    edit(&mut state);
    Envelope {
        state: &serde_json::to_vec(&state).expect("JSON"),
        ..envelope
    }
    .encode()
}

#[test]
fn a_snapshot_from_another_build_falls_back_to_replay() {
    let (outcome, process) =
        recover_from(|bytes| edit_state(&bytes, |state| state["header"]["build"] = "0.10.1+0000000000000000".into()));

    assert_replayed_from_the_start(&outcome, &process, "another psychoscript build");
}

#[test]
fn corrupt_snapshot_bytes_fall_back_to_replay() {
    let (outcome, process) = recover_from(|mut bytes| {
        // A digit inside psychoscript's state, which its hash covers.
        let state = bytes.windows(8).position(|w| w == b"\"state\":").expect("a state");
        let at = state + bytes[state..].iter().position(u8::is_ascii_digit).expect("a digit");
        bytes[at] = if bytes[at] == b'9' { b'1' } else { bytes[at] + 1 };
        bytes
    });
    assert_replayed_from_the_start(&outcome, &process, "does not match its hash");

    let (outcome, process) = recover_from(|bytes| bytes[..bytes.len() / 2].to_vec());
    assert_replayed_from_the_start(&outcome, &process, "Invalid snapshot");
}

#[test]
fn bytes_that_are_not_a_snapshot_fall_back_to_replay() {
    let (outcome, process) = recover_from(|_| b"{\"format\":4}".to_vec());

    assert_replayed_from_the_start(&outcome, &process, "not a code mode snapshot");
}

#[test]
fn a_snapshot_of_another_run_or_program_falls_back_to_replay() {
    let (outcome, process) = recover_from(|bytes| edit_state(&bytes, |state| state["header"]["runId"] = "other".into()));
    assert_replayed_from_the_start(&outcome, &process, "another run");

    let (outcome, process) = recover_from(|bytes| {
        edit_state(&bytes, |state| {
            let code = state["header"]["source"]["code"].as_str().expect("code").replace("1e9", "1e8");
            state["header"]["source"]["code"] = code.into();
        })
    });
    assert_replayed_from_the_start(&outcome, &process, "another program");
}

#[test]
fn a_snapshot_stored_with_another_count_falls_back_to_replay() {
    let journal = new_journal();
    let first = Process::new(JournalHost::new(&journal), false);
    assert!(first
        .run(SEQUENTIAL, first.options(Some(2), None), &one_per_poll(&[0, 1, 2]))
        .is_none());
    let snapshot = first.snapshots.last();
    let second = Process::new(JournalHost::new(&journal), false);

    let outcome = second
        .run(
            SEQUENTIAL,
            second.options(
                None,
                Some(ResumePoint {
                    delivered: 3,
                    bytes: snapshot.bytes,
                }),
            ),
            &one_per_poll(&[3, 4]),
        )
        .expect("the run ends");

    assert_replayed_from_the_start(&outcome, &second, "covers 2 results, not the 3");
}

// ---------- Stalled and repeated replays fail ----------

/// A journal for `echo({ v })` calls: `(callId, v)` in `seq` order.
fn journal_of(records: &[(u64, &str)]) -> Journal {
    let records = records
        .iter()
        .map(|(call_id, v)| Record {
            call_id: *call_id,
            tool: "echo".to_owned(),
            args: serde_json::json!({ "v": v }).to_string(),
            outcome: Ok(serde_json::json!(v).to_string()),
        })
        .collect();
    Arc::new(Mutex::new(records))
}

#[test]
fn a_replay_waiting_for_a_call_the_program_never_makes_fails_as_stalled() {
    // The journal delivered call 5 first, but this program only ever makes call 0.
    let process = Process::new(JournalHost::new(&journal_of(&[(5, "x"), (0, "a")])), false);

    let outcome = process
        .run(r#"return await tools.echo({ v: "a" })"#, process.options(None, None), &[])
        .expect("the run ends instead of waiting");

    assert!(matches!(outcome.divergence, Some(Divergence::Stalled { waiting_for: 0 })), "{:?}", outcome.divergence);
    assert_eq!(outcome.outcome.error.map(|error| error.kind).as_deref(), Some("ReplayDiverged"));
}

#[test]
fn a_replay_whose_order_the_program_cannot_follow_fails_as_stalled() {
    // b was delivered before a, but this program only calls b once it has a.
    let program = r#"
        const a = await tools.echo({ v: "a" })
        return [a, await tools.echo({ v: "b" })]
        "#;
    let process = Process::new(JournalHost::new(&journal_of(&[(1, "b"), (0, "a")])), false);

    let outcome = process.run(program, process.options(Some(1), None), &[]).expect("the run ends");

    assert!(matches!(outcome.divergence, Some(Divergence::Stalled { waiting_for: 0 })), "{:?}", outcome.divergence);
    assert_eq!(process.host.call_ids(), [0]);
}

#[test]
fn a_stall_after_a_resume_is_detected_too() {
    let journal = new_journal();
    let first = Process::new(JournalHost::new(&journal), false);
    assert!(first
        .run(SEQUENTIAL, first.options(Some(2), None), &one_per_poll(&[0, 1, 2]))
        .is_none());
    // A record for d's seq of call 7, which this program never makes, and d after it.
    let extra = lock(&journal_of(&[(7, "z"), (3, "d")])).clone();
    lock(&journal).extend(extra);
    let second = Process::new(JournalHost::new(&journal), false);

    let outcome = second
        .run(SEQUENTIAL, second.options(None, Some(first.snapshots.last())), &[])
        .expect("the run ends");

    assert!(matches!(outcome.start, RunStart::FromSnapshot { delivered: 2 }));
    assert!(matches!(outcome.divergence, Some(Divergence::Stalled { waiting_for: 3 })), "{:?}", outcome.divergence);
}

#[test]
fn a_replay_that_goes_on_live_does_not_stall_while_it_computes() {
    // Calls 0 and 1 are journaled out of call order; the program computes between them, then goes on live.
    let program = r#"
        const spin = (n) => { let s = 0; for (let i = 0; i < n; i++) s = (s + i) % 1000003; return s }
        const a = tools.echo({ v: "a" })
        await null
        spin(200000)
        const b = tools.echo({ v: "b" })
        const first = await Promise.race([a, b])
        return [first, await a, await b, await tools.echo({ v: "c" })]
        "#;
    let process = Process::new(JournalHost::new(&journal_of(&[(1, "b"), (0, "a")])), true);

    let outcome = process.run(program, process.options(None, None), &[vec![2]]).expect("the run ends");

    assert!(outcome.divergence.is_none(), "{:?}", outcome.divergence);
    assert_eq!(value(&outcome), serde_json::json!(["b", "a", "b", "c"]));
}

#[test]
fn a_result_delivered_twice_fails_as_repeated() {
    let program = r#"
        const a = await tools.echo({ v: "a" })
        return [a, await tools.echo({ v: "b" })]
        "#;
    let journal = journal_of(&[(0, "a"), (1, "b")]);
    let host = JournalHost::new(&journal);
    // A broken journal: b recorded with a's seq.
    let mut replayed = host.replayed.clone();
    replayed.get_mut(&1).expect("b").0 = 0;
    let host = Arc::new(JournalHost {
        replayed,
        journal: Arc::clone(&host.journal),
        state: Mutex::default(),
    });
    let process = Process::new(host, false);

    let outcome = process.run(program, process.options(None, None), &[]).expect("the run ends");

    assert!(matches!(outcome.divergence, Some(Divergence::Repeated { seq: 0 })), "{:?}", outcome.divergence);
}

#[test]
fn two_calls_waiting_with_the_same_seq_fail_as_repeated() {
    // Under `Promise.all`, a and b both wait for turn 1 before c takes turn 0. Each must still be woken when turn 1
    // comes: if one were lost, the run would stall on turn 2 instead of naming the repeated result.
    let program = r#"
        return await Promise.all([tools.echo({ v: "a" }), tools.echo({ v: "b" }), tools.echo({ v: "c" })])
        "#;
    let journal = journal_of(&[(2, "c"), (0, "a"), (1, "b")]);
    let host = JournalHost::new(&journal);
    // A broken journal: b recorded with a's seq.
    let mut replayed = host.replayed.clone();
    replayed.get_mut(&1).expect("b").0 = 1;
    let host = Arc::new(JournalHost {
        replayed,
        journal: Arc::clone(&host.journal),
        state: Mutex::default(),
    });
    let process = Process::new(host, false);

    let outcome = process.run(program, process.options(None, None), &[]).expect("the run ends");

    assert!(matches!(outcome.divergence, Some(Divergence::Repeated { seq: 1 })), "{:?}", outcome.divergence);
    assert_eq!(process.host.call_ids(), [0, 1, 2]);
}

#[test]
fn a_full_replay_gives_the_same_result_as_the_original() {
    let journal = new_journal();
    let first = Process::new(JournalHost::new(&journal), false);
    let original = first
        .run(SEQUENTIAL, first.options(None, None), &one_per_poll(&[0, 1, 2, 3, 4]))
        .expect("the run ends");

    let second = Process::new(JournalHost::new(&journal), false);
    let replayed = second.run(SEQUENTIAL, second.options(Some(2), None), &[]).expect("the run ends");

    assert_eq!(value(&replayed), value(&original));
    assert!(second.host.ran().is_empty());
    // The journal answered every call at once, so the run never waited: snapshots are only taken while it waits.
    assert!(second.snapshots.delivered().is_empty());
}

// ---------- Cost ----------

/// What a snapshot costs: prints the size and the time a suspend, save and resume in place adds per snapshot, for a
/// calculator-like program and for one that keeps 10,000 numbers. Run with
/// `cargo test --release --features cli -- --ignored --nocapture snapshot_cost`.
#[test]
#[ignore = "a measurement, not a test"]
fn snapshot_cost() {
    let calculator = r#"
        const steps = []
        let x = 1
        for (let i = 0; i < 40; i++) {
          const op = ["plus", "minus", "multiply", "divide"][i % 4]
          x = await tools.echo({ v: Math.round((x * 1.5 + i) * 100) / 100 })
          steps.push({ step: i, op, value: x, note: "step " + i + " applied " + op })
        }
        return { result: x, steps: steps.length }
        "#;
    let heavy = r#"
        const kept = Array.from({ length: 10000 }, (_, i) => i * 1.5)
        let x = 0
        for (let i = 0; i < 40; i++) x = await tools.echo({ v: x + kept[i * 250] })
        return x
        "#;
    for (name, program) in [("calculator", calculator), ("10,000 numbers", heavy)] {
        let time = |every: Option<u64>| {
            let started = Instant::now();
            let mut runs = 0;
            let mut sizes = Vec::new();
            while started.elapsed() < Duration::from_secs(2) {
                let process = Process::new(JournalHost::eager(&new_journal()), true);
                let wakes = Arc::new(Wakes::default());
                let waker = Waker::from(Arc::clone(&wakes));
                let mut cx = Context::from_waker(&waker);
                let sink: Arc<dyn SnapshotSink> = process.snapshots.clone();
                let mut run = pin!(process.runtime.execute_durable(
                    program.to_owned(),
                    RUN_ID.to_owned(),
                    None,
                    process.options(every, None),
                    sink
                ));
                loop {
                    if let Poll::Ready(outcome) = run.as_mut().poll(&mut cx) {
                        assert!(outcome.outcome.error.is_none(), "{:?}", outcome.outcome.error);
                        break;
                    }
                    let _ = wakes.wait(Duration::from_secs(5));
                }
                runs += 1;
                sizes = lock(&process.snapshots.saved).iter().map(|point| point.bytes.len()).collect();
            }
            (started.elapsed() / runs, sizes)
        };
        let (plain, _) = time(None);
        let (every_one, sizes) = time(Some(1));
        println!(
            "{name}: 40 calls in {plain:?} without snapshots, {every_one:?} with one per result: {:?} per snapshot, \
             {} to {} bytes",
            every_one.saturating_sub(plain) / 40,
            sizes.first().copied().unwrap_or_default(),
            sizes.last().copied().unwrap_or_default(),
        );
    }
}

// ---------- Calls refused for their arguments ----------

/// One chain catches a call refused for its arguments and goes on; the other makes a call after its own first result.
const REFUSED_ARGUMENTS: &str = r#"
    async function refused() {
      await tools.echo({ v: "a" })
      let caught
      try { await tools.echo("not an object") } catch (e) { caught = e.name + ": " + e.message }
      return [caught, await tools.echo({ v: "a2" })]
    }
    async function plain() {
      await tools.echo({ v: "b" })
      return await tools.echo({ v: "b2" })
    }
    return await Promise.all([refused(), plain()])
    "#;

#[test]
fn a_replay_makes_the_same_calls_after_a_refused_one_however_its_results_are_grouped() {
    let journal = new_journal();
    let live = Process::new(JournalHost::new(&journal), false);
    let original = live
        .run(REFUSED_ARGUMENTS, live.options(None, None), &one_per_poll(&[0, 1, 2, 3, 4]))
        .expect("the run ends");
    let expected = serde_json::json!([["TypeError: tools.echo takes one object of named arguments", "a2"], "b2"]);
    assert_eq!(value(&original), expected);

    // The journal answers every replayed call at once, so one poll takes both chains' first results.
    let replay = Process::new(JournalHost::new(&journal), false);
    let replayed = replay
        .run(REFUSED_ARGUMENTS, replay.options(None, None), &[])
        .expect("the replay ends");

    assert!(replayed.divergence.is_none(), "{:?}", replayed.divergence);
    assert_eq!(value(&replayed), expected);
    assert_eq!(replay.host.ran(), [0_u64; 0]);
}
