//! The harness of the tear property tests in `tests/`: generated programs made of chains of tool calls, hosts whose
//! calls finish only when the test releases them, and drivers that poll a run by hand, as the library's own
//! `delivery_order_tests` and `durable_tests` do, so a test decides which results each poll of a run can take.
//!
//! A program is a few **chains** run under `Promise.all`; chain `c` makes its calls `c.0`, `c.1`, … one after the
//! other, each only once the previous one's result has reached it, and logs each result (`"c.i"`, or `"!c.i"` for a
//! failed call) as it arrives. Some calls pass a string instead of an object, which the library refuses with a
//! `TypeError` once the host has journaled it. A **delivery order** is an interleaving of the chains' calls, the only orders a program
//! can receive its results in. A **release schedule** is the order the host lets its calls finish in, in batches, one
//! batch before each poll: any order at all, unrelated to the delivery order, so that results are often ready before
//! their turn, or before their call is even made.

use std::collections::{BTreeSet, HashMap, HashSet};
use std::future::{poll_fn, Future};
use std::pin::{pin, Pin};
use std::sync::{Arc, Condvar, Mutex, MutexGuard, PoisonError};
use std::task::{Context, Poll, Wake, Waker};
use std::time::Duration;

use koog_codemode::{
    testing, CodeModeRuntime, Determinism, DurableOptions, DurableOutcome, ProgramOutcome, ResumePoint, SnapshotSink,
    ToolCallError, ToolHost, ToolOutcome, ToolReply,
};
use tear_pbt::prelude::*;

/// The run id every run here uses: call keys are `run:<callId>`.
pub const RUN_ID: &str = "run";

/// `CodeModeTool`'s default cap on a run's computing time, as production sets it: its timer never fires here.
pub const TIMEOUT_MS: Option<u64> = Some(10_000);

/// The seed and clock of every run, as a durable run has them.
pub const DETERMINISM: Determinism = Determinism {
    seed: 42,
    start_epoch_ms: 1_700_000_000_000,
};

/// How long to wait for a suspend to be answered before calling the run broken.
const SUSPEND_DEADLINE: Duration = Duration::from_secs(10);

/// The one tool programs call: `call({ k })` returns `k`, or fails with `k` as its message when the host says so.
pub const TOOL: &str = "call";

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

// ---------- Programs and schedules ----------

/// The `index`th call of chain `chain`, labelled `"<chain>.<index>"` in its arguments and in the program's log.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub struct Key {
    pub chain: usize,
    pub index: usize,
}

impl Key {
    pub fn label(self) -> String {
        format!("{}.{}", self.chain, self.index)
    }
}

/// How a chain waits for each result: an `async` loop with `try`/`await`, or `.then` callbacks that make the next call.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Style {
    Await,
    Then,
}

/// A program: chains of calls under `Promise.all`. Each result is logged as it arrives, followed by one draw of
/// `Math.random`, so a run that resumed with the wrong random state, or received results in another order, shows it.
#[derive(Clone, Debug)]
pub struct Program {
    /// Each chain's number of calls and style.
    pub chains: Vec<(usize, Style)>,
    /// How many microtask ticks each chain lets pass between a result and its next call, so that other chains' results
    /// and calls interleave with them inside one poll.
    pub ticks: usize,
    /// The calls that pass their label itself instead of an object of arguments, which are refused.
    pub refused: BTreeSet<Key>,
}

impl Program {
    pub fn source(&self) -> String {
        let chains: Vec<String> = self
            .chains
            .iter()
            .enumerate()
            .map(|(c, (n, style))| match style {
                Style::Await => format!("awaitChain({c}, {n}, {})", self.ticks + c % 2),
                Style::Then => format!("thenChain({c}, {n}, 0, {})", self.ticks + c % 2),
            })
            .collect();
        format!(
            r#"
            const log = [], draws = []
            const refused = new Set({refused})
            const call = (k) => tools.{TOOL}(refused.has(k) ? k : {{ k }})
              .catch((e) => {{ throw refused.has(k) && e.name === "TypeError" ? new Error(k) : e }})
            const got = (v) => {{ log.push(v); draws.push(Math.floor(Math.random() * 1e6)) }}
            async function ticks(t) {{ for (let j = 0; j < t; j++) await null }}
            async function awaitChain(c, n, t) {{
              for (let i = 0; i < n; i++) {{
                try {{ got(await call(c + "." + i)) }} catch (e) {{ got("!" + e.message) }}
                await ticks(t)
              }}
            }}
            function thenChain(c, n, i, t) {{
              if (i >= n) return Promise.resolve()
              return call(c + "." + i)
                .then(got, (e) => got("!" + e.message))
                .then(() => ticks(t))
                .then(() => thenChain(c, n, i + 1, t))
            }}
            await Promise.all([{}])
            return {{ log, draws }}
            "#,
            chains.join(", "),
            refused = serde_json::json!(self.refused.iter().map(|key| key.label()).collect::<Vec<_>>()),
        )
    }

    pub fn keys(&self) -> Vec<Key> {
        self.chains
            .iter()
            .enumerate()
            .flat_map(|(chain, (n, _))| (0..*n).map(move |index| Key { chain, index }))
            .collect()
    }
}

/// A program, one delivery order of its results, a release schedule, and which calls fail.
#[derive(Clone, Debug)]
pub struct Case {
    pub program: Program,
    /// Every call, in an order the program can receive their results in.
    pub delivery: Vec<Key>,
    /// Every call, in the batches the host releases them in, one batch before each poll.
    pub releases: Vec<Vec<Key>>,
    /// The calls whose tool fails.
    pub failing: BTreeSet<Key>,
}

/// The most chains a program has, and the most calls a chain makes.
const MAX_CHAINS: usize = 4;
const MAX_CALLS: usize = 3;
const MAX_KEYS: usize = MAX_CHAINS * MAX_CALLS;

impl Case {
    /// Builds a case from raw draws, which shrink toward one chain of one call, delivered and released in program
    /// order, one per poll, none failing.
    fn build(
        chains: Vec<(usize, bool)>,
        ticks: usize,
        picks: Vec<u8>,
        release_keys: Vec<u8>,
        cuts: Vec<bool>,
        fails: Vec<bool>,
        refusals: Vec<bool>,
    ) -> Self {
        let mut program = Program {
            chains: chains
                .into_iter()
                .map(|(n, then)| (n, if then { Style::Then } else { Style::Await }))
                .collect(),
            ticks,
            refused: BTreeSet::new(),
        };
        // An interleaving of the chains: at each step, the picked chain among those with calls left.
        let mut next = vec![0; program.chains.len()];
        let mut delivery = Vec::new();
        for pick in picks {
            let open: Vec<usize> = (0..next.len()).filter(|&c| next[c] < program.chains[c].0).collect();
            if open.is_empty() {
                break;
            }
            let chain = open[usize::from(pick) % open.len()];
            delivery.push(Key {
                chain,
                index: next[chain],
            });
            next[chain] += 1;
        }
        let releases = schedule(&delivery, &release_keys, &cuts);
        let drawn = |draws: &[bool]| -> BTreeSet<Key> {
            let picked = delivery.iter().zip(draws).filter(|(_, drawn)| **drawn);
            picked.map(|(key, _)| *key).collect()
        };
        let failing = drawn(&fails);
        program.refused = drawn(&refusals);
        Self {
            program,
            delivery,
            releases,
            failing,
        }
    }

    /// The generator of cases: up to four chains of up to three calls.
    pub fn gen() -> Gen<Case> {
        gens::tuple((
            gens::vec(
                gens::tuple((gens::usize_range(1..=MAX_CALLS), gens::bool())),
                1..=MAX_CHAINS,
            ),
            gens::usize_range(0..=2),
            gens::vec(gens::u8_range(0..=255), MAX_KEYS),
            schedule_draws(),
            gens::vec(gens::bool_with_prob(0.2), MAX_KEYS),
            gens::vec(gens::bool_with_prob(0.15), MAX_KEYS),
        ))
        .map(|(chains, ticks, picks, (release_keys, cuts), fails, refusals)| {
            Case::build(chains, ticks, picks, release_keys, cuts, fails, refusals)
        })
    }

    /// [`Case::gen`] without refused calls: outside a durable run they don't reach the host, so they have no `seq`.
    pub fn gen_answered() -> Gen<Case> {
        Case::gen().map(|mut case| {
            case.program.refused.clear();
            case
        })
    }

    /// A case with a second release schedule, drawn independently of the first: what a recovery releases.
    pub fn gen_with_recovery() -> Gen<(Case, Vec<Vec<Key>>)> {
        gens::tuple((Case::gen(), schedule_draws())).map(|(case, (ranks, cuts))| {
            let again = schedule(&case.delivery, &ranks, &cuts);
            (case, again)
        })
    }

    /// A case with `1..=n` more release schedules, each drawn independently: one per recovery.
    pub fn gen_with_recoveries(n: usize) -> Gen<(Case, Vec<Vec<Vec<Key>>>)> {
        gens::tuple((Case::gen(), gens::vec(schedule_draws(), 1..=n))).map(|(case, draws)| {
            let schedules = draws
                .iter()
                .map(|(ranks, cuts)| schedule(&case.delivery, ranks, cuts))
                .collect();
            (case, schedules)
        })
    }

    /// What the program logs when it receives its results in `order`.
    pub fn log_for(&self, order: &[Key]) -> Vec<String> {
        order.iter().map(|key| self.entry(*key)).collect()
    }

    fn entry(&self, key: Key) -> String {
        if self.failing.contains(&key) || self.program.refused.contains(&key) {
            format!("!{}", key.label())
        } else {
            key.label()
        }
    }

    /// Whether `order` releases a call before an earlier call of its chain: one the program can't have made yet.
    pub fn releases_ahead(&self) -> bool {
        let mut seen: HashSet<Key> = HashSet::new();
        for key in self.releases.iter().flatten() {
            if key.index > 0
                && !seen.contains(&Key {
                    chain: key.chain,
                    index: key.index - 1,
                })
            {
                return true;
            }
            seen.insert(*key);
        }
        false
    }
}

/// The draws of a release schedule: a rank and a cut for each call.
fn schedule_draws() -> Gen<(Vec<u8>, Vec<bool>)> {
    gens::tuple((
        gens::vec(gens::u8_range(0..=MAX_KEYS as u8), MAX_KEYS),
        gens::vec(gens::bool(), MAX_KEYS),
    ))
}

/// `keys` sorted by their drawn rank, so all zeros keeps their order, and cut into batches where `cuts` says.
fn schedule(keys: &[Key], ranks: &[u8], cuts: &[bool]) -> Vec<Vec<Key>> {
    let mut ranked: Vec<(u8, usize, Key)> = keys.iter().enumerate().map(|(at, key)| (ranks[at], at, *key)).collect();
    ranked.sort_unstable();
    let mut batches: Vec<Vec<Key>> = Vec::new();
    for (at, (_, _, key)) in ranked.into_iter().enumerate() {
        if at == 0 || cuts[at] {
            batches.push(Vec::new());
        }
        batches.last_mut().expect("a batch").push(key);
    }
    batches
}

/// The `k` argument of a call, or the string a refused call passed, as a key.
fn key_of(args_json: &str) -> Key {
    let args: serde_json::Value = serde_json::from_str(args_json).expect("arguments are JSON");
    let label = args["k"].as_str().or(args.as_str()).unwrap_or_else(|| panic!("no k in {args_json}"));
    let (chain, index) = label.split_once('.').expect("<chain>.<index>");
    Key {
        chain: chain.parse().expect("a chain"),
        index: index.parse().expect("an index"),
    }
}

fn call_id(call_key: &str) -> u64 {
    call_key
        .strip_prefix(&format!("{RUN_ID}:"))
        .and_then(|id| id.parse().ok())
        .unwrap_or_else(|| panic!("unexpected call key {call_key}"))
}

fn outcome_of(result: &Result<String, String>) -> ToolOutcome {
    match result {
        Ok(value_json) => ToolOutcome::Success {
            value_json: value_json.clone(),
        },
        Err(reason) => ToolOutcome::Failure { reason: reason.clone() },
    }
}

/// What `key`'s call gives the program: its label as a JSON string, or a failure with it as the message.
fn result_of(key: Key, failing: &BTreeSet<Key>) -> Result<String, String> {
    if failing.contains(&key) {
        Err(key.label())
    } else {
        Ok(serde_json::Value::String(key.label()).to_string())
    }
}

// ---------- Releasing calls ----------

/// The calls a host has let finish, and the futures waiting for theirs.
#[derive(Default)]
struct Releases {
    released: HashSet<Key>,
    waiting: HashMap<Key, Vec<Waker>>,
}

impl Releases {
    /// Lets `keys` finish, waking those already waiting in this order.
    fn release(state: &Mutex<Self>, keys: &[Key]) {
        for key in keys {
            let wakers = {
                let mut state = lock(state);
                state.released.insert(*key);
                state.waiting.remove(key).unwrap_or_default()
            };
            wakers.into_iter().for_each(Waker::wake);
        }
    }

    /// Finishes once `key` is released.
    async fn wait(state: &Mutex<Self>, key: Key) {
        poll_fn(|cx| {
            let mut state = lock(state);
            if state.released.contains(&key) {
                Poll::Ready(())
            } else {
                state.waiting.entry(key).or_default().push(cx.waker().clone());
                Poll::Pending
            }
        })
        .await;
    }
}

/// The waker a test polls a run with: it records that it was woken.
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

/// Polls `run` until it ends, or waits on the host with no suspend in progress (`None`).
fn settle<T, F: Future<Output = T>>(
    run: &mut Pin<&mut F>,
    wakes: &Wakes,
    cx: &mut Context<'_>,
    runtime: &CodeModeRuntime,
) -> Option<T> {
    loop {
        let _ = wakes.take();
        if let Poll::Ready(outcome) = run.as_mut().poll(cx) {
            return Some(outcome);
        }
        // Woken while it was being polled (a turn passing): poll again.
        if wakes.take() {
            continue;
        }
        if testing::suspend_pending(runtime) {
            assert!(wakes.wait(SUSPEND_DEADLINE), "a suspend was never answered");
            continue;
        }
        return None;
    }
}

/// Drives `run`, releasing each of `batches` through `release` before one poll; `None` if it still waits after the
/// last batch.
fn drive<T, F: Future<Output = T>>(
    run: F,
    runtime: &CodeModeRuntime,
    batches: &[Vec<Key>],
    release: impl Fn(&[Key]),
) -> Option<T> {
    let wakes = Arc::new(Wakes::default());
    let waker = Waker::from(Arc::clone(&wakes));
    let mut cx = Context::from_waker(&waker);
    let mut run = pin!(run);
    let mut outcome = settle(&mut run, &wakes, &mut cx, runtime);
    for batch in batches {
        if outcome.is_some() {
            break;
        }
        release(batch);
        outcome = settle(&mut run, &wakes, &mut cx, runtime);
    }
    outcome
}

/// The program's `{ log, draws }`, or its error.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Value {
    pub log: Vec<String>,
    pub draws: Vec<u64>,
}

pub fn value(outcome: &ProgramOutcome) -> Result<Value, String> {
    match (&outcome.value_json, &outcome.error) {
        (Some(json), None) => {
            let value: serde_json::Value = serde_json::from_str(json).map_err(|e| e.to_string())?;
            Ok(Value {
                log: serde_json::from_value(value["log"].clone()).map_err(|e| e.to_string())?,
                draws: serde_json::from_value(value["draws"].clone()).map_err(|e| e.to_string())?,
            })
        }
        (_, Some(error)) => Err(format!("{}: {}", error.kind, error.message)),
        (None, None) => Err("no value and no error".to_owned()),
    }
}

// ---------- Plain runs, with the turn gate ----------

/// A host for [`CodeModeRuntime::execute`] that answers each call with its place in a fixed delivery order as `seq`,
/// once the test releases it.
struct GateHost {
    seqs: HashMap<Key, u64>,
    failing: BTreeSet<Key>,
    releases: Mutex<Releases>,
}

#[async_trait::async_trait]
impl ToolHost for GateHost {
    async fn call(&self, _call_key: String, _name: String, args_json: String) -> Result<ToolReply, ToolCallError> {
        let key = key_of(&args_json);
        Releases::wait(&self.releases, key).await;
        Ok(ToolReply {
            seq: Some(self.seqs[&key]),
            outcome: outcome_of(&result_of(key, &self.failing)),
        })
    }
}

/// Runs `case`'s program with its delivery order as the `seq`s and its release schedule; `None` if it still waits
/// once everything is released.
pub fn run_gated(case: &Case) -> Option<Result<Value, String>> {
    let host = Arc::new(GateHost {
        seqs: case
            .delivery
            .iter()
            .enumerate()
            .map(|(seq, key)| (*key, seq as u64))
            .collect(),
        failing: case.failing.clone(),
        releases: Mutex::default(),
    });
    let runtime = testing::in_place_runtime(vec![TOOL.to_owned()], host.clone(), TIMEOUT_MS, None, Some(DETERMINISM));
    let run = runtime.execute(case.program.source(), Some(RUN_ID.to_owned()), None);
    drive(run, &runtime, &case.releases, |keys| {
        Releases::release(&host.releases, keys)
    })
    .map(|outcome| value(&outcome))
}

// ---------- Durable runs, over a journal ----------

/// One journaled result.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Record {
    pub call_id: u64,
    pub key: Key,
    pub result: Result<String, String>,
}

/// A run's journal, shared by the processes of one test: records in `seq` order.
pub type Journal = Arc<Mutex<Vec<Record>>>;

/// One process's journaling host, as the Kotlin journal behaves: once the test releases a call, a call whose call id is
/// journaled gets its recorded result and `seq`; any other runs live and is appended with the next `seq`; a call made
/// again (after a snapshot) gets the reply it got the first time.
pub struct JournalHost {
    journal: Journal,
    replayed: HashMap<u64, (u64, Record)>,
    failing: BTreeSet<Key>,
    releases: Mutex<Releases>,
    state: Mutex<HostState>,
}

#[derive(Default)]
struct HostState {
    /// The calls that ran live, each when it was appended.
    ran: Vec<Key>,
    /// What this process appended, by call id.
    appended: HashMap<u64, (u64, Result<String, String>)>,
}

impl JournalHost {
    pub fn new(journal: &Journal, failing: &BTreeSet<Key>) -> Arc<Self> {
        let replayed = lock(journal)
            .iter()
            .enumerate()
            .map(|(seq, record)| (record.call_id, (seq as u64, record.clone())))
            .collect();
        Arc::new(Self {
            journal: Arc::clone(journal),
            replayed,
            failing: failing.clone(),
            releases: Mutex::default(),
            state: Mutex::default(),
        })
    }

    pub fn ran(&self) -> Vec<Key> {
        lock(&self.state).ran.clone()
    }

    fn reply(seq: u64, result: &Result<String, String>) -> ToolReply {
        ToolReply {
            seq: Some(seq),
            outcome: outcome_of(result),
        }
    }
}

#[async_trait::async_trait]
impl ToolHost for JournalHost {
    async fn call(&self, call_key: String, _name: String, args_json: String) -> Result<ToolReply, ToolCallError> {
        let id = call_id(&call_key);
        let key = key_of(&args_json);
        // Journaled or not, a call is in flight until the test releases it: the Kotlin journal answers even a
        // replayed call from a coroutine, on another thread, some time later.
        Releases::wait(&self.releases, key).await;
        if let Some((seq, record)) = self.replayed.get(&id) {
            if record.key != key {
                return Err(ToolCallError::Failed {
                    reason: format!(
                        "call {id} diverged from the journal: {key:?}, journaled {:?}",
                        record.key
                    ),
                });
            }
            return Ok(Self::reply(*seq, &record.result));
        }
        let mut state = lock(&self.state);
        if let Some((seq, result)) = state.appended.get(&id) {
            return Ok(Self::reply(*seq, result));
        }
        let result = result_of(key, &self.failing);
        let mut journal = lock(&self.journal);
        let seq = journal.len() as u64;
        journal.push(Record {
            call_id: id,
            key,
            result: result.clone(),
        });
        let _ = state.appended.insert(id, (seq, result.clone()));
        state.ran.push(key);
        Ok(Self::reply(seq, &result))
    }
}

/// Keeps every snapshot it is given, in order.
#[derive(Default)]
pub struct Snapshots {
    saved: Mutex<Vec<ResumePoint>>,
}

impl SnapshotSink for Snapshots {
    fn save(&self, delivered: u64, bytes: Vec<u8>) {
        lock(&self.saved).push(ResumePoint { delivered, bytes });
    }
}

impl Snapshots {
    pub fn delivered(&self) -> Vec<u64> {
        lock(&self.saved).iter().map(|point| point.delivered).collect()
    }

    /// Every snapshot taken, in order.
    pub fn all(&self) -> Vec<ResumePoint> {
        lock(&self.saved)
            .iter()
            .map(|point| ResumePoint {
                delivered: point.delivered,
                bytes: point.bytes.clone(),
            })
            .collect()
    }

    /// The `n`th snapshot taken.
    pub fn get(&self, n: usize) -> ResumePoint {
        let saved = lock(&self.saved);
        ResumePoint {
            delivered: saved[n].delivered,
            bytes: saved[n].bytes.clone(),
        }
    }
}

/// One process of a test: a runtime for the run, as `CodeModeTool` makes one, with its host and its snapshots.
pub struct Process {
    pub runtime: Arc<CodeModeRuntime>,
    pub host: Arc<JournalHost>,
    pub snapshots: Arc<Snapshots>,
}

impl Process {
    pub fn new(journal: &Journal, failing: &BTreeSet<Key>) -> Self {
        Self::limited(journal, failing, None)
    }

    /// A process whose run may make at most `max_tool_calls` calls.
    pub fn limited(journal: &Journal, failing: &BTreeSet<Key>, max_tool_calls: Option<u64>) -> Self {
        let host = JournalHost::new(journal, failing);
        let runtime = testing::in_place_runtime(
            vec![TOOL.to_owned()],
            host.clone(),
            TIMEOUT_MS,
            max_tool_calls,
            Some(DETERMINISM),
        );
        Self {
            runtime,
            host,
            snapshots: Arc::default(),
        }
    }

    /// Options for a run that claimed the journal as it is now.
    pub fn options(&self, snapshot_every: Option<u64>, resume: Option<ResumePoint>) -> DurableOptions {
        DurableOptions {
            journaled: lock(&self.host.journal).len() as u64,
            snapshot_every,
            resume,
        }
    }

    /// Runs `program`, releasing each of `batches` before one poll; `None` if it still waits after the last batch, when
    /// it is dropped: a crash.
    pub fn run(&self, program: &Program, options: DurableOptions, batches: &[Vec<Key>]) -> Option<DurableOutcome> {
        let sink: Arc<dyn SnapshotSink> = self.snapshots.clone();
        let run = self
            .runtime
            .execute_durable(program.source(), RUN_ID.to_owned(), None, options, sink);
        drive(run, &self.runtime, batches, |keys| {
            Releases::release(&self.host.releases, keys)
        })
    }
}

/// How [`Process::run_aborted`] aborts a run.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum AbortAt {
    /// Once the run waits on the host.
    Waiting,
    /// Right after the poll that takes the last batch's first results, which may have just asked for a suspend.
    OnePoll,
}

impl Process {
    /// Runs `program` as [`Process::run`] does, then aborts it as `at` says. Returns the outcome, and whether the abort
    /// ended the run rather than finding it finished; `None` if the aborted run still waits.
    pub fn run_aborted(
        &self,
        program: &Program,
        options: DurableOptions,
        batches: &[Vec<Key>],
        at: AbortAt,
    ) -> Option<(DurableOutcome, bool)> {
        let sink: Arc<dyn SnapshotSink> = self.snapshots.clone();
        let mut run = pin!(self
            .runtime
            .execute_durable(program.source(), RUN_ID.to_owned(), None, options, sink));
        let wakes = Arc::new(Wakes::default());
        let waker = Waker::from(Arc::clone(&wakes));
        let mut cx = Context::from_waker(&waker);
        let mut outcome = settle(&mut run, &wakes, &mut cx, &self.runtime);
        for (n, batch) in batches.iter().enumerate() {
            if outcome.is_some() {
                break;
            }
            Releases::release(&self.host.releases, batch);
            outcome = if at == AbortAt::OnePoll && n == batches.len() - 1 {
                match run.as_mut().poll(&mut cx) {
                    Poll::Ready(outcome) => Some(outcome),
                    Poll::Pending => None,
                }
            } else {
                settle(&mut run, &wakes, &mut cx, &self.runtime)
            };
        }
        if let Some(outcome) = outcome {
            return Some((outcome, false));
        }
        self.runtime.abort();
        // One poll must do: an abort waits for nothing, a suspend in progress included.
        match run.as_mut().poll(&mut cx) {
            Poll::Ready(outcome) => Some((outcome, true)),
            Poll::Pending => None,
        }
    }
}

pub fn new_journal() -> Journal {
    Arc::default()
}

pub fn records(journal: &Journal) -> Vec<Record> {
    lock(journal).clone()
}

pub fn journal_of(records: Vec<Record>) -> Journal {
    Arc::new(Mutex::new(records))
}
