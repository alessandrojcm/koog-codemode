//! Deterministic tests of the order in which tool results reach a program, for ADR 0001's ordering argument.
//!
//! Each test drives [`CodeModeRuntime::execute`] by polling it by hand, with no async runtime, against a
//! [`ScriptedHost`] whose call futures finish only when the test releases them. Before each poll the test decides which
//! results are ready and in which order their futures wake, so it decides exactly which results psychoscript takes in
//! one `poll_ready` batch. The runtime is built as production builds it, with the real `tool_function` and
//! [`Sequencer`](super::Sequencer); only offload is off by default, so no worker thread decides when the run is polled
//! (the `offload` tests turn it back on).
//!
//! - Part 1: with the turn gate, results reach the program in `seq` order whatever order their futures wake in, within
//!   one poll or across polls; without it (no `seq`), they arrive in wake order.
//! - Part 2: for a fixed delivery order, every way of splitting it into consecutive poll batches gives the same
//!   observable trace: the value, the logs and the calls the host saw, in order.
//!
//! What a poll does, in psychoscript 0.10.3. `execute` drives `Runtime::execute_async` with `ProgramOptions::run_id`,
//! that is `Program::run_async`. Results leave their futures only in `Tasks::poll_ready`, which polls the futures woken
//! since its last call in wake order and returns the finished ones, in that order, for the inbox. Within one poll of the
//! run, `Program::poll_run` calls it at the top of each pass of its loop, and loops again while a task is ready, so a
//! turn passed during one pass is taken in the next pass of the same poll. Each path that could move work elsewhere:
//! - Offload: a stretch of compute past 1 ms moves to a worker thread, which runs `Vm::drive` (vm.rs) and never
//!   `poll_ready`. Host code the worker meets, including a new call's first poll, is handed back to the driving thread
//!   and runs there in order. While the run is away, woken futures wait in the ready list for the next `poll_ready`, so
//!   offload only changes how results are grouped. [`offloaded_stretches_of_compute_show_the_same_trace`] runs with it
//!   on.
//! - Round trips: psychoscript's test mode (`PSYCHOSCRIPT_ROUNDTRIP=1`) saves the run and restores it into a fresh VM at
//!   host stops and loop checkpoints, building its globals again as a resume does. Gradle runs this whole suite a
//!   second time in that mode; [`a_run_restored_into_a_fresh_vm_keeps_its_turn`] asserts a restore happened.
//! - Time limits: the runtime sets `timeout_ms` (here as `CodeModeTool` does), whose timer only wakes the run at the
//!   deadline to end it; `slice_ms` is unset, so the slice bookkeeping does nothing.
//! - Unreachable here: `block` and `pending_block` (host.rs), the other callers of `poll_ready`, serve synchronous host
//!   functions, and this runtime registers only async ones; `Vm::drain_jobs` serves live sessions, which it never makes.

use std::collections::{HashMap, HashSet};
use std::future::{poll_fn, Future};
use std::pin::{pin, Pin};
use std::sync::{Arc, Condvar, Mutex, MutexGuard, PoisonError};
use std::task::{Context, Poll, Wake, Waker};
use std::time::Duration;

use super::{
    CodeModeRuntime, Determinism, ProgramOutcome, RuntimeLimits, ToolCallError, ToolHost, ToolOutcome, ToolReply,
};

const RUN_ID: &str = "run";

/// `CodeModeTool`'s default cap on a run's computing time, as production sets it: it arms a timer that never fires here.
const TIMEOUT_MS: Option<u64> = Some(10_000);

/// The tools every test program sees: `echo({ v })` returns `v`, `fail({ v })` fails with `v` as its message.
fn tool_names() -> Vec<String> {
    vec!["echo".to_owned(), "fail".to_owned()]
}

/// A tool host whose calls finish only once the test releases them.
struct ScriptedHost {
    /// Call ids in delivery order: with `gated`, a call's `seq` is its index here.
    order: Vec<u64>,
    /// Whether replies carry a `seq`, which turns the gate on, as a durable run's do.
    gated: bool,
    state: Mutex<HostState>,
}

#[derive(Default)]
struct HostState {
    /// Every call the host saw, as `<call key> <tool> <args>`, in the order it saw them.
    calls: Vec<String>,
    /// Calls whose result was released before the program made them: ready on their first poll, at launch.
    ready_at_launch: usize,
    released: HashSet<u64>,
    waiting: HashMap<u64, Waker>,
}

impl ScriptedHost {
    fn new(order: &[u64], gated: bool) -> Arc<Self> {
        Arc::new(Self {
            order: order.to_vec(),
            gated,
            state: Mutex::default(),
        })
    }

    fn lock(&self) -> MutexGuard<'_, HostState> {
        self.state.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// Lets the calls `ids` finish, waking those already waiting in this order. A call not made yet finishes as soon as
    /// it is made: its future is ready on its first poll.
    fn release(&self, ids: &[u64]) {
        for id in ids {
            let waker = {
                let mut state = self.lock();
                state.released.insert(*id);
                state.waiting.remove(id)
            };
            if let Some(waker) = waker {
                waker.wake();
            }
        }
    }

    fn calls(&self) -> Vec<String> {
        self.lock().calls.clone()
    }

    fn seq(&self, id: u64) -> u64 {
        let index = self
            .order
            .iter()
            .position(|&delivered| delivered == id)
            .unwrap_or_else(|| panic!("call {id} is not in the delivery order {:?}", self.order));
        index as u64
    }
}

#[async_trait::async_trait]
impl ToolHost for ScriptedHost {
    async fn call(&self, call_key: String, name: String, args_json: String) -> Result<ToolReply, ToolCallError> {
        let id: u64 = call_key
            .strip_prefix(&format!("{RUN_ID}:"))
            .and_then(|id| id.parse().ok())
            .unwrap_or_else(|| panic!("unexpected call key {call_key}"));
        {
            let mut state = self.lock();
            state.calls.push(format!("{call_key} {name} {args_json}"));
            if state.released.contains(&id) {
                state.ready_at_launch += 1;
            }
        }
        poll_fn(|cx| {
            let mut state = self.lock();
            if state.released.contains(&id) {
                Poll::Ready(())
            } else {
                state.waiting.insert(id, cx.waker().clone());
                Poll::Pending
            }
        })
        .await;
        let args: serde_json::Value = serde_json::from_str(&args_json).expect("arguments are JSON");
        let value = &args["v"];
        let outcome = if name == "fail" {
            let reason = value.as_str().map_or_else(|| value.to_string(), str::to_owned);
            ToolOutcome::Failure { reason }
        } else {
            ToolOutcome::Success {
                value_json: value.to_string(),
            }
        };
        let seq = self.gated.then(|| self.seq(id));
        Ok(ToolReply { seq, outcome })
    }
}

/// The waker the test polls the run with: it records that it was woken.
#[derive(Default)]
struct Wakes {
    woken: Mutex<bool>,
    changed: Condvar,
}

impl Wake for Wakes {
    fn wake(self: Arc<Self>) {
        self.wake_by_ref();
    }

    fn wake_by_ref(self: &Arc<Self>) {
        *self.woken.lock().unwrap_or_else(PoisonError::into_inner) = true;
        self.changed.notify_all();
    }
}

impl Wakes {
    /// Whether it was woken since the last call, clearing it.
    fn take(&self) -> bool {
        std::mem::take(&mut *self.woken.lock().unwrap_or_else(PoisonError::into_inner))
    }

    /// Waits up to `timeout` to be woken; whether it was, clearing it.
    fn wait(&self, timeout: Duration) -> bool {
        let woken = self.woken.lock().unwrap_or_else(PoisonError::into_inner);
        let (mut woken, _) = self
            .changed
            .wait_timeout_while(woken, timeout, |woken| !*woken)
            .unwrap_or_else(PoisonError::into_inner);
        std::mem::take(&mut *woken)
    }
}

/// Everything a run shows the outside: what the program returned or failed with, what it logged, and the calls the
/// host saw, in order.
#[derive(Debug, Clone, PartialEq, Eq)]
struct Trace {
    value: Option<String>,
    error: Option<String>,
    logs: Vec<String>,
    calls: Vec<String>,
}

/// One program to run: its source, the tool results' delivery order (call ids), and its clock and randomness.
struct Case {
    name: &'static str,
    program: &'static str,
    order: &'static [u64],
    determinism: Option<Determinism>,
}

impl Case {
    const fn new(name: &'static str, program: &'static str, order: &'static [u64]) -> Self {
        Self {
            name,
            program,
            order,
            determinism: None,
        }
    }
}

struct Ran {
    trace: Trace,
    /// How many times the run woke the test while the test had released nothing and the run was not polled: a stretch
    /// of compute coming back from a worker thread.
    unprompted_wakes: usize,
    /// How many polls with results released it took to finish.
    batches_used: usize,
    /// How many calls were ready at launch (see [`HostState::ready_at_launch`]).
    ready_at_launch: usize,
    /// How many times the run's globals were built: more than once when psychoscript restored it into a fresh VM.
    globals_built: usize,
}

/// How long an offloaded run may compute on its worker before the test takes it as waiting on the host. Waiting longer
/// only changes which grouping a schedule ends up testing, never what it asserts.
const OFFLOAD_GRACE: Duration = Duration::from_millis(100);

/// Polls the run until it waits on the host (`None`) or ends.
fn settle<F: Future<Output = ProgramOutcome>>(
    run: &mut Pin<&mut F>,
    wakes: &Wakes,
    cx: &mut Context<'_>,
    offload: bool,
    unprompted_wakes: &mut usize,
) -> Option<ProgramOutcome> {
    loop {
        let _ = wakes.take();
        if let Poll::Ready(outcome) = run.as_mut().poll(cx) {
            return Some(outcome);
        }
        // Woken while it was being polled (a turn passing): polling again finds nothing new to take.
        if wakes.take() {
            continue;
        }
        if offload && wakes.wait(OFFLOAD_GRACE) {
            *unprompted_wakes += 1;
            continue;
        }
        return None;
    }
}

/// Runs `case`, releasing each of `batches` before one poll of the run, in the order given.
fn run(case: &Case, batches: &[Vec<u64>], gated: bool, offload: bool) -> Ran {
    let host = ScriptedHost::new(case.order, gated);
    let limits = RuntimeLimits::timeout(TIMEOUT_MS);
    let runtime = CodeModeRuntime::make(tool_names(), host.clone(), limits, case.determinism, offload);
    let wakes = Arc::new(Wakes::default());
    let waker = Waker::from(Arc::clone(&wakes));
    let mut cx = Context::from_waker(&waker);
    let mut execution = pin!(runtime.execute(case.program.to_owned(), Some(RUN_ID.to_owned()), None));
    let mut unprompted_wakes = 0;
    let mut outcome = settle(&mut execution, &wakes, &mut cx, offload, &mut unprompted_wakes);
    let mut batches_used = 0;
    for batch in batches {
        // Nothing the test does wakes the run between polls: a wake now is a worker handing the run back after a
        // stretch that outlasted the grace. Let it reach the host again before releasing more.
        while outcome.is_none() && wakes.take() {
            unprompted_wakes += 1;
            outcome = settle(&mut execution, &wakes, &mut cx, offload, &mut unprompted_wakes);
        }
        if outcome.is_some() {
            break;
        }
        host.release(batch);
        batches_used += 1;
        outcome = settle(&mut execution, &wakes, &mut cx, offload, &mut unprompted_wakes);
    }
    let outcome = outcome.unwrap_or_else(|| {
        panic!(
            "{}: the run still waits after every result was released ({batches:?}); calls: {:#?}",
            case.name,
            host.calls()
        )
    });
    let ready_at_launch = host.lock().ready_at_launch;
    Ran {
        trace: Trace {
            value: outcome.value_json,
            error: outcome.error.map(|e| format!("{}: {}", e.kind, e.message)),
            logs: outcome.logs,
            calls: host.calls(),
        },
        unprompted_wakes,
        batches_used,
        ready_at_launch,
        globals_built: runtime.sequencers.built.load(std::sync::atomic::Ordering::Relaxed),
    }
}

/// Every way to split `order` into consecutive non-empty batches: 2^(n-1) of them.
fn partitions(order: &[u64]) -> Vec<Vec<Vec<u64>>> {
    let gaps = order.len().saturating_sub(1);
    (0..1u32 << gaps)
        .map(|cuts| {
            let mut batches = vec![Vec::new()];
            for (index, id) in order.iter().enumerate() {
                if index > 0 && cuts & (1 << (index - 1)) != 0 {
                    batches.push(Vec::new());
                }
                batches.last_mut().expect("a batch").push(*id);
            }
            batches
        })
        .collect()
}

fn reversed(batches: &[Vec<u64>]) -> Vec<Vec<u64>> {
    batches
        .iter()
        .map(|batch| batch.iter().rev().copied().collect())
        .collect()
}

/// Every permutation of `items`.
fn permutations(items: &[u64]) -> Vec<Vec<u64>> {
    if items.len() <= 1 {
        return vec![items.to_vec()];
    }
    let mut all = Vec::new();
    for (index, first) in items.iter().enumerate() {
        let mut rest = items.to_vec();
        rest.remove(index);
        for mut tail in permutations(&rest) {
            tail.insert(0, *first);
            all.push(tail);
        }
    }
    all
}

/// Whether psychoscript's round-trip test mode is on (`PSYCHOSCRIPT_ROUNDTRIP=1`): it saves every run and restores it
/// into a fresh VM at host stops and after loops run 64 iterations, then 128 and so on.
fn round_trips() -> bool {
    std::env::var_os("PSYCHOSCRIPT_ROUNDTRIP").is_some_and(|v| v == "1")
}

/// What a Part 2 sweep found.
struct Sweep {
    /// The trace every schedule showed.
    trace: Trace,
    schedules: usize,
    /// How many schedules released a result before the program made its call, so that it was ready at launch: where
    /// grouping changes when calls launch relative to the results around them.
    ready_at_launch: usize,
}

/// Part 2 for `case`: runs it, gated, under every partition of its delivery order into poll batches, each batch woken
/// in delivery order and in reverse, and asserts every schedule shows the same trace as one result per poll.
fn assert_same_trace_under_every_grouping(case: &Case, offload: bool) -> Sweep {
    let one_per_poll: Vec<Vec<u64>> = case.order.iter().map(|id| vec![*id]).collect();
    let reference = run(case, &one_per_poll, true, false).trace;
    assert!(reference.error.is_none(), "{}: {reference:#?}", case.name);
    let mut schedules = 0;
    let mut unprompted_wakes = 0;
    let mut ready_at_launch = 0;
    for batches in partitions(case.order) {
        for schedule in [batches.clone(), reversed(&batches)] {
            let ran = run(case, &schedule, true, offload);
            assert_eq!(
                ran.trace, reference,
                "{}: schedule {schedule:?} shows another trace than one result per poll",
                case.name
            );
            unprompted_wakes += ran.unprompted_wakes;
            ready_at_launch += usize::from(ran.ready_at_launch > 0);
            schedules += 1;
        }
    }
    assert_eq!(schedules, 2 << (case.order.len() - 1));
    if offload {
        assert!(
            unprompted_wakes > 0,
            "{}: the run never moved to a worker thread",
            case.name
        );
    }
    Sweep {
        trace: reference,
        schedules,
        ready_at_launch,
    }
}

fn value(trace: &Trace) -> serde_json::Value {
    serde_json::from_str(trace.value.as_deref().expect("a value")).expect("JSON")
}

// ---------- Part 1: the gate decides the order ----------

/// Four calls in parallel; the program returns the order their results reached it in.
const ARRIVAL: Case = Case::new(
    "arrival",
    r#"
    const order = []
    await Promise.all([0, 1, 2, 3].map((i) => tools.echo({ v: i }).then((v) => order.push(v))))
    return order
    "#,
    &[0, 1, 2, 3],
);

fn arrival_order(trace: &Trace) -> Vec<u64> {
    serde_json::from_value(value(trace)).expect("an array of call ids")
}

/// Runs [`ARRIVAL`] with the delivery order `order`, releasing `batches`.
fn arrival(order: &[u64], batches: &[Vec<u64>], gated: bool) -> Ran {
    let order: &'static [u64] = Box::leak(order.to_vec().into_boxed_slice());
    run(&Case { order, ..ARRIVAL }, batches, gated, false)
}

#[test]
fn gated_results_reach_the_program_in_seq_order_whatever_order_they_wake_in_within_one_poll() {
    let ids = [0, 1, 2, 3];
    for order in permutations(&ids) {
        for wake_order in permutations(&ids) {
            let ran = arrival(&order, std::slice::from_ref(&wake_order), true);

            assert_eq!(ran.batches_used, 1);
            assert_eq!(arrival_order(&ran.trace), order, "woken in the order {wake_order:?}");
        }
    }
}

#[test]
fn without_a_seq_results_reach_the_program_in_the_order_they_wake_in_within_one_poll() {
    let ids = [0, 1, 2, 3];
    for wake_order in permutations(&ids) {
        // The delivery order is ignored: replies carry no seq.
        let ran = arrival(&ids, std::slice::from_ref(&wake_order), false);

        assert_eq!(arrival_order(&ran.trace), wake_order);
    }
}

#[test]
fn a_gated_result_woken_a_poll_before_its_turn_waits_for_it() {
    let ids = [0, 1, 2, 3];
    for order in permutations(&ids) {
        // One result per poll, last turn first.
        let backwards: Vec<Vec<u64>> = order.iter().rev().map(|id| vec![*id]).collect();

        let gated = arrival(&order, &backwards, true);
        let ungated = arrival(&order, &backwards, false);

        assert_eq!(arrival_order(&gated.trace), order);
        let wake_order: Vec<u64> = order.iter().rev().copied().collect();
        assert_eq!(arrival_order(&ungated.trace), wake_order);
    }
}

// ---------- Part 2: grouping into polls is not observable ----------

#[test]
fn race_and_any() {
    let case = Case::new(
        "race and any",
        r#"
        const a = tools.echo({ v: "a" }), b = tools.echo({ v: "b" }), c = tools.fail({ v: "c" })
        const first = await Promise.race([a, b, c].map((p) => p.catch((e) => "caught " + e.message)))
        console.log("race", first)
        const any = await Promise.any([c, b, a])
        console.log("any", any)
        const d = await tools.echo({ v: first + " / " + any })
        return [first, any, d]
        "#,
        // c fails first, then b, then a; d is made once race and any are settled.
        &[2, 1, 0, 3],
    );

    let Sweep {
        trace,
        schedules,
        ready_at_launch,
    } = assert_same_trace_under_every_grouping(&case, false);
    assert!(ready_at_launch > 0, "no schedule had a call ready at launch");

    assert_eq!(value(&trace), serde_json::json!(["caught c", "b", "caught c / b"]));
    assert_eq!(schedules, 16);
}

#[test]
fn all_and_all_settled() {
    let case = Case::new(
        "all and allSettled",
        r#"
        const settled = await Promise.allSettled([tools.echo({ v: 1 }), tools.fail({ v: "no" }), tools.echo({ v: 3 })])
        console.log(JSON.stringify(settled))
        const both = await Promise.all([tools.echo({ v: 4 }), tools.echo({ v: 5 })])
        const failed = await Promise.all([tools.echo({ v: 6 }), tools.fail({ v: "nope" })]).catch((e) => e.message)
        return [settled.map((s) => s.status), both, failed]
        "#,
        // allSettled's three out of order, all's two reversed, then the failing all's failure first.
        &[1, 2, 0, 4, 3, 6, 5],
    );

    let Sweep {
        trace,
        schedules,
        ready_at_launch,
    } = assert_same_trace_under_every_grouping(&case, false);
    assert!(ready_at_launch > 0, "no schedule had a call ready at launch");

    assert_eq!(
        value(&trace),
        serde_json::json!([["fulfilled", "rejected", "fulfilled"], [4, 5], "nope"])
    );
    assert_eq!(schedules, 128);
}

/// Each chain makes a new call from a `then` callback while the other chain's result is still pending.
const THEN_CHAINS: &str = r#"
    const log = []
    const chain = (name) => tools.echo({ v: name })
      .then((v) => { log.push("got " + v); return tools.echo({ v: v + "+" }) })
      .then((v) => { log.push("got " + v); return v })
    const results = await Promise.all([chain("a"), chain("b")])
    console.log(log.join(", "))
    return results
    "#;

#[test]
fn then_callbacks_making_new_calls_while_others_are_pending() {
    // b first, so its follow-up is call 2; then a, whose follow-up is call 3.
    let b_first = Case::new("then chains, b first", THEN_CHAINS, &[1, 0, 2, 3]);
    // a, then a's follow-up (call 2) while b is still pending, then b and its follow-up (call 3).
    let follow_up_first = Case::new("then chains, follow-up first", THEN_CHAINS, &[0, 2, 1, 3]);

    let Sweep {
        trace: b_first,
        schedules,
        ready_at_launch,
    } = assert_same_trace_under_every_grouping(&b_first, false);
    assert!(ready_at_launch > 0, "no schedule had a call ready at launch");
    let Sweep {
        trace: follow_up_first,
        ready_at_launch,
        ..
    } = assert_same_trace_under_every_grouping(&follow_up_first, false);
    assert!(ready_at_launch > 0, "no schedule had a call ready at launch");

    assert_eq!(b_first.logs, ["got b, got a, got b+, got a+"]);
    assert_eq!(follow_up_first.logs, ["got a, got a+, got b, got b+"]);
    assert_eq!(schedules, 16);
}

#[test]
fn a_race_between_an_old_call_and_one_made_in_a_callback() {
    let program = r#"
        const slow = tools.echo({ v: "slow" })
        const fresh = tools.echo({ v: "first" }).then((v) => tools.echo({ v: v + "-next" }))
        const winner = await Promise.race([slow, fresh])
        await Promise.all([slow, fresh])
        return winner
        "#;
    let fresh_wins = Case::new("race, the new call wins", program, &[1, 2, 0]);
    let slow_wins = Case::new("race, the old call wins", program, &[1, 0, 2]);

    let Sweep {
        trace: fresh_wins,
        schedules,
        ready_at_launch,
    } = assert_same_trace_under_every_grouping(&fresh_wins, false);
    assert!(ready_at_launch > 0, "no schedule had a call ready at launch");
    let Sweep {
        trace: slow_wins,
        ready_at_launch,
        ..
    } = assert_same_trace_under_every_grouping(&slow_wins, false);
    assert!(ready_at_launch > 0, "no schedule had a call ready at launch");

    assert_eq!(value(&fresh_wins), "first-next");
    assert_eq!(value(&slow_wins), "slow");
    assert_eq!(schedules, 8);
}

#[test]
fn async_functions_awaiting_in_loops() {
    let case = Case::new(
        "async loops",
        r#"
        async function worker(name, n) {
          let acc = name
          for (let i = 0; i < n; i++) {
            acc += ":" + (await tools.echo({ v: name + i }))
            console.log(name, i)
          }
          return acc
        }
        return await Promise.all([worker("x", 3), worker("y", 2)])
        "#,
        // y0, then x0; y1 (call 2) and x1 (call 3) were made in that order; then x2 (call 4).
        &[1, 0, 2, 3, 4],
    );

    let Sweep {
        trace,
        schedules,
        ready_at_launch,
    } = assert_same_trace_under_every_grouping(&case, false);
    assert!(ready_at_launch > 0, "no schedule had a call ready at launch");

    assert_eq!(value(&trace), serde_json::json!(["x:x0:x1:x2", "y:y0:y1"]));
    assert_eq!(trace.logs, ["y 0", "x 0", "y 1", "x 1", "x 2"]);
    assert_eq!(schedules, 32);
}

#[test]
fn microtasks_interleaved_with_tool_results() {
    let case = Case::new(
        "microtasks",
        r#"
        const events = []
        const ticks = (label, n) => {
          let p = Promise.resolve()
          for (let i = 0; i < n; i++) p = p.then(() => events.push(label + i))
          return p
        }
        const background = ticks("t", 6)
        const a = tools.echo({ v: "a" }).then((v) => { events.push(v); return ticks(v, 3) })
        const b = tools.echo({ v: "b" }).then(async (v) => {
          events.push(v)
          await null
          events.push(v + " after await")
          const c = tools.echo({ v: "c" })
          await ticks("bc", 2)
          events.push("bc done")
          return c
        })
        Promise.resolve().then(() => events.push("early"))
        await Promise.all([background, a, b])
        events.push("end")
        return events
        "#,
        // b, whose callback makes c (call 2), then a, then c.
        &[1, 0, 2],
    );

    let Sweep {
        trace,
        schedules,
        ready_at_launch,
    } = assert_same_trace_under_every_grouping(&case, false);
    assert!(ready_at_launch > 0, "no schedule had a call ready at launch");

    let events: Vec<String> = serde_json::from_value(value(&trace)).expect("strings");
    let b = events.iter().position(|e| e == "b").expect("b");
    let a = events.iter().position(|e| e == "a").expect("a");
    assert!(b < a, "{events:?}");
    // Every microtask b's result starts runs before a's result is taken.
    assert!(events[b..a].contains(&"bc done".to_owned()), "{events:?}");
    assert_eq!(schedules, 8);
}

#[test]
fn rejected_tool_results() {
    let case = Case::new(
        "rejections",
        r#"
        const f = tools.fail({ v: "boom" })
        const g = tools.echo({ v: "ok" })
        const h = tools.fail({ v: "late" })
        const first = await g.then((v) => "got " + v)
        let caught
        try { await f } catch (e) { caught = [e instanceof Error, e.message] }
        const all = await Promise.all([h, Promise.resolve(1)]).then(() => "all ok", (e) => "all failed: " + e.message)
        return [first, caught, all]
        "#,
        // Both failures arrive before anything handles them, then g.
        &[0, 2, 1],
    );

    // Every call is made up front, so no result is ever ready at launch.
    let Sweep { trace, schedules, .. } = assert_same_trace_under_every_grouping(&case, false);

    assert_eq!(
        value(&trace),
        serde_json::json!(["got ok", [true, "boom"], "all failed: late"])
    );
    assert_eq!(schedules, 8);
}

#[test]
fn math_random_and_date_now_between_awaits() {
    let case = Case {
        determinism: Some(Determinism {
            seed: 42,
            start_epoch_ms: 1_700_000_000_000,
        }),
        ..Case::new(
            "random and clock",
            r#"
            const out = [Math.random(), Date.now(), crypto.randomUUID()]
            const a = tools.echo({ v: "a" })
            const b = tools.echo({ v: "b" })
            out.push(await b, Math.random())
            out.push(await a, Math.random(), Date.now())
            const winner = await Promise.race([tools.echo({ v: String(out[0]).slice(0, 6) }), tools.echo({ v: "d" })])
            out.push(winner, Math.random())
            return out
            "#,
            // b, a, then d (call 3) beats call 2.
            &[1, 0, 3, 2],
        )
    };

    let Sweep {
        trace,
        schedules,
        ready_at_launch,
    } = assert_same_trace_under_every_grouping(&case, false);
    assert!(ready_at_launch > 0, "no schedule had a call ready at launch");

    let out = value(&trace);
    assert_eq!(out[1], 1_700_000_000_000_i64);
    assert_eq!(out[7], 1_700_000_000_000_i64);
    assert_eq!(out[8], "d");
    assert_ne!(out[0], out[4]);
    assert_eq!(schedules, 16);
}

// ---------- Restores: psychoscript builds the run's globals again ----------

#[test]
fn a_run_restored_into_a_fresh_vm_keeps_its_turn() {
    let case = Case::new(
        "restore",
        r#"
        const spin = (n) => { let s = 0; for (let i = 0; i < n; i++) s += i; return s }
        const [a, b] = await Promise.all([tools.echo({ v: "a" }), tools.echo({ v: "b" })])
        // No call in flight and the turn at 2: a round trip restores the run here.
        const s = spin(1000)
        const c = tools.echo({ v: a + b + s }), d = tools.echo({ v: "d" })
        const winner = await Promise.race([c, d])
        return [winner, await c, await d]
        "#,
        // b, a, then d beats c.
        &[1, 0, 3, 2],
    );

    let Sweep {
        trace,
        schedules,
        ready_at_launch,
    } = assert_same_trace_under_every_grouping(&case, false);
    assert!(ready_at_launch > 0, "no schedule had a call ready at launch");

    assert_eq!(value(&trace), serde_json::json!(["d", "ab499500", "d"]));
    assert_eq!(schedules, 16);
    let one_per_poll: Vec<Vec<u64>> = case.order.iter().map(|id| vec![*id]).collect();
    let globals_built = run(&case, &one_per_poll, true, false).globals_built;
    if round_trips() {
        assert!(globals_built > 1, "the run was never restored into a fresh VM");
    } else {
        assert_eq!(globals_built, 1);
    }
}

// ---------- Offload: a worker thread decides when the run is polled ----------

/// The run moves to the worker only after a stretch of compute passes 1 ms, and in round-trip mode psychoscript stops
/// for a round trip at least every 65,536 ticks (back-edges and calls), each stop starting the next stretch's 1 ms over.
/// So `spin` does several steps of arithmetic per iteration: a stretch of that many ticks lasts several milliseconds,
/// and the run still moves, and stays away long enough for the test to see it come back, on a fast machine.
#[test]
fn offloaded_stretches_of_compute_show_the_same_trace() {
    let case = Case::new(
        "offload",
        r#"
        const spin = (n) => {
          let s = 0
          for (let i = 0; i < n; i++) {
            s = (s + i * 7) % 1000003; s = (s * 31 + i) % 1000003; s = (s + i * 13) % 1000003; s = (s * 17 + i) % 1000003
            s = (s + i * 11) % 1000003; s = (s * 29 + i) % 1000003; s = (s + i * 19) % 1000003; s = (s * 23 + i) % 1000003
          }
          return s
        }
        const a = tools.echo({ v: "a" }), b = tools.echo({ v: "b" })
        const first = await Promise.race([a, b])
        const c = tools.echo({ v: first + spin(50000) })
        const rest = await Promise.all([a, b].map((p) => p.then((v) => v + spin(25000))))
        return [first, await c, rest]
        "#,
        // b, then a, then c.
        &[1, 0, 2],
    );

    let Sweep {
        trace,
        schedules,
        ready_at_launch,
    } = assert_same_trace_under_every_grouping(&case, true);
    assert!(ready_at_launch > 0, "no schedule had a call ready at launch");

    assert_eq!(value(&trace)[0], "b");
    assert_eq!(schedules, 8);
}
