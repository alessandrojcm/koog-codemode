//! A C ABI over [`koog_codemode`], which the Odin package in `odin/codemode` binds. Its declarations there
//! (`foreign.odin`) mirror the `repr(C)` types and the `kcm_` functions here: change both together.
//!
//! - **Runs block.** [`kcm_execute`] and [`kcm_execute_durable`] drive a run on the calling thread until it ends.
//! - **Callbacks run on that thread**, inside that call, and never after it returned (see [`Driving`]).
//! - **Tool calls are answered by handle.** The host gets a [`Call`] and answers it once with [`kcm_call_reply`], from
//!   any thread, during the callback or later, so calls a program makes together can run at the same time.
//! - **Strings are UTF-8, as pointer and length.** Invalid UTF-8 is read with replacement characters. Strings passed in
//!   are copied; how long strings passed out live is said where they are.

use std::any::Any;
use std::cell::{Cell, RefCell};
use std::ffi::c_void;
use std::future::Future;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::pin::{pin, Pin};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::task::{Context, Poll, Wake, Waker};
use std::thread::Thread;

use koog_codemode::{
    CodeModeRuntime, Determinism, Divergence, DurableOptions, DurableOutcome, ProgramError,
    ProgramOutcome, ResumePoint, RunStart, RuntimeClock, RuntimeLimits, SnapshotSink,
    ToolCallError, ToolHost, ToolOutcome, ToolReply,
};

// ---------- Types shared with the host ----------

/// Borrowed bytes, laid out as an Odin `string` or `[]u8`. `data` may be null when `len` is 0.
#[repr(C)]
#[derive(Clone, Copy)]
pub struct Bytes {
    data: *const u8,
    len: usize,
}

impl Bytes {
    const EMPTY: Self = Self {
        data: std::ptr::null(),
        len: 0,
    };

    fn of(bytes: &[u8]) -> Self {
        Self {
            data: bytes.as_ptr(),
            len: bytes.len(),
        }
    }

    /// # Safety
    /// `data` must point to `len` readable bytes, unless `len` is 0.
    unsafe fn to_vec(self) -> Vec<u8> {
        unsafe { slice(self.data, self.len) }.to_vec()
    }

    /// # Safety
    /// As for [`Bytes::to_vec`].
    unsafe fn to_text(self) -> String {
        String::from_utf8_lossy(unsafe { slice(self.data, self.len) }).into_owned()
    }

    /// The text, or `None` if it is empty.
    ///
    /// # Safety
    /// As for [`Bytes::to_vec`].
    unsafe fn to_optional_text(self) -> Option<String> {
        (self.len > 0).then(|| unsafe { self.to_text() })
    }
}

/// # Safety
/// `data` must point to `len` readable values, unless `len` is 0.
unsafe fn slice<'a, T>(data: *const T, len: usize) -> &'a [T] {
    if len == 0 {
        &[]
    } else {
        unsafe { std::slice::from_raw_parts(data, len) }
    }
}

/// [`RuntimeLimits`], where 0 is no limit.
#[repr(C)]
pub struct Limits {
    timeout_ms: u64,
    /// 0 is [`RuntimeClock::Wall`], 1 [`RuntimeClock::ThreadCpu`].
    clock: u32,
    slice_ms: u64,
    max_steps: u64,
    max_heap_bytes: u64,
    max_tool_calls: u64,
}

impl Limits {
    fn runtime(&self) -> RuntimeLimits {
        let limit = |value: u64| (value > 0).then_some(value);
        RuntimeLimits {
            timeout_ms: limit(self.timeout_ms),
            clock: if self.clock == 1 {
                RuntimeClock::ThreadCpu
            } else {
                RuntimeClock::Wall
            },
            slice_ms: limit(self.slice_ms),
            max_steps: limit(self.max_steps),
            max_heap_bytes: limit(self.max_heap_bytes),
            max_tool_calls: limit(self.max_tool_calls),
        }
    }
}

/// [`Determinism`].
#[repr(C)]
pub struct Seed {
    seed: u64,
    start_epoch_ms: i64,
}

/// Starts tool call `call`. The host reads `call`'s strings until it answers it.
pub type OnCall = unsafe extern "C" fn(data: *mut c_void, call: *mut Call);

/// Takes a snapshot, as [`SnapshotSink::save`] does. `bytes` is the host's only until it returns.
pub type OnSnapshot = unsafe extern "C" fn(data: *mut c_void, delivered: u64, bytes: *const Bytes);

/// What [`kcm_runtime_new`] makes a runtime of.
#[repr(C)]
pub struct RuntimeOptions {
    tool_names: *const Bytes,
    tool_names_len: usize,
    on_call: OnCall,
    data: *mut c_void,
    limits: Limits,
    /// Null for real time and randomness.
    determinism: *const Seed,
}

/// One program run.
#[repr(C)]
pub struct Run {
    code: Bytes,
    /// Empty for a random one, except in a durable run.
    run_id: Bytes,
    /// A JSON object, or empty for no bindings.
    bindings_json: Bytes,
}

/// [`DurableOptions`] and the snapshot sink of a durable run.
#[repr(C)]
pub struct Durability {
    journaled: u64,
    /// 0 for never.
    snapshot_every: u64,
    /// Whether to continue from the snapshot in the two fields after it.
    resume: bool,
    resume_delivered: u64,
    resume_bytes: Bytes,
    on_snapshot: Option<OnSnapshot>,
    data: *mut c_void,
}

/// How a run ended. Everything it points to belongs to it, until [`kcm_outcome_free`].
#[repr(C)]
pub struct Outcome {
    /// Whether the program completed: then `value_json` is set, otherwise the two error fields.
    ok: bool,
    value_json: Bytes,
    error_kind: Bytes,
    error_message: Bytes,
    logs: *const Bytes,
    logs_len: usize,

    // Of a durable run; zero for others.
    /// 0 is [`RunStart::FromStart`], 1 [`RunStart::FromSnapshot`], 2 [`RunStart::SnapshotRejected`].
    start: u32,
    start_delivered: u64,
    start_reason: Bytes,
    /// 0 is none, 1 [`Divergence::Stalled`], 2 [`Divergence::Repeated`].
    divergence: u32,
    divergence_seq: u64,
    snapshots_taken: u64,
    snapshot_failures: *const Bytes,
    snapshot_failures_len: usize,

    /// What the pointers above point into. Moving it moves none of the heap data they point at.
    _owned: Owned,
}

struct Owned {
    _strings: Vec<String>,
    _lists: Vec<Vec<Bytes>>,
}

impl Owned {
    fn text(&mut self, text: String) -> Bytes {
        let bytes = Bytes::of(text.as_bytes());
        self._strings.push(text);
        bytes
    }

    fn list(&mut self, texts: Vec<String>) -> (*const Bytes, usize) {
        let list: Vec<Bytes> = texts.into_iter().map(|text| self.text(text)).collect();
        let parts = (list.as_ptr(), list.len());
        self._lists.push(list);
        parts
    }
}

impl Outcome {
    fn plain(outcome: ProgramOutcome) -> Self {
        let mut owned = Owned {
            _strings: Vec::new(),
            _lists: Vec::new(),
        };
        let ok = outcome.error.is_none();
        let value_json = outcome
            .value_json
            .map_or(Bytes::EMPTY, |value| owned.text(value));
        let (error_kind, error_message) =
            outcome.error.map_or((Bytes::EMPTY, Bytes::EMPTY), |error| {
                (owned.text(error.kind), owned.text(error.message))
            });
        let (logs, logs_len) = owned.list(outcome.logs);
        Self {
            ok,
            value_json,
            error_kind,
            error_message,
            logs,
            logs_len,
            start: 0,
            start_delivered: 0,
            start_reason: Bytes::EMPTY,
            divergence: 0,
            divergence_seq: 0,
            snapshots_taken: 0,
            snapshot_failures: std::ptr::null(),
            snapshot_failures_len: 0,
            _owned: owned,
        }
    }

    fn durable(durable: DurableOutcome) -> Self {
        let mut outcome = Self::plain(durable.outcome);
        match durable.start {
            RunStart::FromStart => {}
            RunStart::FromSnapshot { delivered } => {
                outcome.start = 1;
                outcome.start_delivered = delivered;
            }
            RunStart::SnapshotRejected { reason } => {
                outcome.start = 2;
                outcome.start_reason = outcome._owned.text(reason);
            }
        }
        match durable.divergence {
            None => {}
            Some(Divergence::Stalled { waiting_for }) => {
                outcome.divergence = 1;
                outcome.divergence_seq = waiting_for;
            }
            Some(Divergence::Repeated { seq }) => {
                outcome.divergence = 2;
                outcome.divergence_seq = seq;
            }
        }
        outcome.snapshots_taken = durable.snapshots_taken;
        (outcome.snapshot_failures, outcome.snapshot_failures_len) =
            outcome._owned.list(durable.snapshot_failures);
        outcome
    }

    /// The outcome of a run that panicked in Rust, which must not unwind into the host.
    fn panicked(panic: &(dyn Any + Send)) -> Self {
        let message = panic
            .downcast_ref::<String>()
            .map(String::as_str)
            .or_else(|| panic.downcast_ref::<&str>().copied())
            .unwrap_or("unknown panic");
        Self::plain(ProgramOutcome {
            value_json: None,
            error: Some(ProgramError {
                kind: "NativePanic".to_owned(),
                message: format!("the native runtime panicked: {message}"),
            }),
            logs: Vec::new(),
        })
    }
}

// ---------- Functions ----------

/// Makes a runtime; free it with [`kcm_runtime_free`].
///
/// # Safety
/// `options` and what it points to must be valid during this call, and `on_call` and `data` until the runtime is freed.
#[no_mangle]
pub unsafe extern "C" fn kcm_runtime_new(options: *const RuntimeOptions) -> *mut CodeModeRuntime {
    let options = unsafe { &*options };
    let tool_names = unsafe { slice(options.tool_names, options.tool_names_len) }
        .iter()
        .map(|name| unsafe { name.to_text() })
        .collect();
    let determinism = unsafe { options.determinism.as_ref() }.map(|seed| Determinism {
        seed: seed.seed,
        start_epoch_ms: seed.start_epoch_ms,
    });
    let host = Arc::new(Host {
        on_call: options.on_call,
        data: HostData(options.data),
    });
    let runtime = CodeModeRuntime::new(tool_names, host, options.limits.runtime(), determinism);
    Arc::into_raw(runtime).cast_mut()
}

/// Frees a runtime. Calls still unanswered stay valid until they are answered.
///
/// # Safety
/// `runtime` must come from [`kcm_runtime_new`], have no run in progress, and not be used again.
#[no_mangle]
pub unsafe extern "C" fn kcm_runtime_free(runtime: *mut CodeModeRuntime) {
    drop(unsafe { Arc::from_raw(runtime.cast_const()) });
}

/// Ends the runtime's runs in progress, and any later one, with an `Aborted` outcome. Any thread may call it.
///
/// # Safety
/// `runtime` must be a live runtime.
#[no_mangle]
pub unsafe extern "C" fn kcm_runtime_abort(runtime: *const CodeModeRuntime) {
    unsafe { &*runtime }.abort();
}

/// [`CodeModeRuntime::execute`], blocking until the run ends. Free the outcome with [`kcm_outcome_free`].
///
/// # Safety
/// `runtime` must be a live runtime, and `run` and what it points to valid during this call.
#[no_mangle]
pub unsafe extern "C" fn kcm_execute(
    runtime: *const CodeModeRuntime,
    run: *const Run,
) -> *mut Outcome {
    let (runtime, run) = unsafe { (&*runtime, &*run) };
    let code = unsafe { run.code.to_text() };
    let (run_id, bindings) = unsafe {
        (
            run.run_id.to_optional_text(),
            run.bindings_json.to_optional_text(),
        )
    };
    drive(|| Outcome::plain(block_on(runtime.execute(code, run_id, bindings))))
}

/// [`CodeModeRuntime::execute_durable`], blocking until the run ends. Free the outcome with [`kcm_outcome_free`].
///
/// # Safety
/// `runtime` must be a live runtime, and `run`, `durability` and what they point to valid during this call.
#[no_mangle]
pub unsafe extern "C" fn kcm_execute_durable(
    runtime: *const CodeModeRuntime,
    run: *const Run,
    durability: *const Durability,
) -> *mut Outcome {
    let (runtime, run, durability) = unsafe { (&*runtime, &*run, &*durability) };
    let (code, run_id) = unsafe { (run.code.to_text(), run.run_id.to_text()) };
    let bindings = unsafe { run.bindings_json.to_optional_text() };
    let options = DurableOptions {
        journaled: durability.journaled,
        snapshot_every: durability
            .on_snapshot
            .and((durability.snapshot_every > 0).then_some(durability.snapshot_every)),
        resume: durability.resume.then(|| ResumePoint {
            delivered: durability.resume_delivered,
            bytes: unsafe { durability.resume_bytes.to_vec() },
        }),
    };
    let sink = Arc::new(Sink {
        on_snapshot: durability.on_snapshot,
        data: HostData(durability.data),
    });
    drive(|| {
        Outcome::durable(block_on(
            runtime.execute_durable(code, run_id, bindings, options, sink),
        ))
    })
}

/// # Safety
/// `outcome` must come from an execute function, and not be used again.
#[no_mangle]
pub unsafe extern "C" fn kcm_outcome_free(outcome: *mut Outcome) {
    drop(unsafe { Box::from_raw(outcome) });
}

/// Answers `call` and frees it: with `text` as the result's JSON if `ok`, otherwise as the message of the `Error` the
/// program sees. `seq` is [`ToolReply::seq`], or null. Any thread may call it, also once the run has ended, when it
/// only frees the call.
///
/// # Safety
/// `call` must come from [`OnCall`] and not be used again. `seq`, unless null, and `text` must be valid during this
/// call.
#[no_mangle]
pub unsafe extern "C" fn kcm_call_reply(
    call: *mut Call,
    seq: *const u64,
    ok: bool,
    text: *const Bytes,
) {
    let call = unsafe { Box::from_raw(call) };
    let text = unsafe { (*text).to_text() };
    let outcome = if ok {
        ToolOutcome::Success { value_json: text }
    } else {
        ToolOutcome::Failure { reason: text }
    };
    let seq = unsafe { seq.as_ref() }.copied();
    call.answer.set(ToolReply { seq, outcome });
}

/// [`koog_codemode::snapshot_build`], valid for as long as the program runs.
///
/// # Safety
/// `build` must be writable.
#[no_mangle]
pub unsafe extern "C" fn kcm_snapshot_build(build: *mut Bytes) {
    static BUILD: std::sync::OnceLock<String> = std::sync::OnceLock::new();
    let text = BUILD.get_or_init(koog_codemode::snapshot_build);
    unsafe { build.write(Bytes::of(text.as_bytes())) };
}

// ---------- Calling the host ----------

/// The host's pointer, handed back to its callbacks.
#[derive(Clone, Copy)]
struct HostData(*mut c_void);

// Safety: it is only handed back to the host, on the thread that is in one of its own execute calls.
unsafe impl Send for HostData {}
unsafe impl Sync for HostData {}

/// A tool call waiting for the host's answer, laid out for the host up to `args_json`.
#[repr(C)]
pub struct Call {
    call_key: Bytes,
    name: Bytes,
    args_json: Bytes,
    /// What the fields above point into.
    _strings: [String; 3],
    answer: Arc<Answer>,
}

impl Call {
    fn new(call_key: String, name: String, args_json: String, answer: Arc<Answer>) -> Self {
        Self {
            call_key: Bytes::of(call_key.as_bytes()),
            name: Bytes::of(name.as_bytes()),
            args_json: Bytes::of(args_json.as_bytes()),
            _strings: [call_key, name, args_json],
            answer,
        }
    }
}

/// Where the host's answer to a call is left for the run.
#[derive(Default)]
struct Answer(Mutex<(Option<ToolReply>, Option<Waker>)>);

impl Answer {
    fn lock(&self) -> MutexGuard<'_, (Option<ToolReply>, Option<Waker>)> {
        self.0.lock().unwrap_or_else(PoisonError::into_inner)
    }

    fn set(&self, reply: ToolReply) {
        let waker = {
            let mut state = self.lock();
            state.0 = Some(reply);
            state.1.take()
        };
        if let Some(waker) = waker {
            waker.wake();
        }
    }
}

/// Ready with the host's answer, but never in the first poll: an answer that is there already, given during the
/// callback, waits for the run to come back to [`block_on`]. koog-codemode sees to aborts and to snapshots that are due
/// only then, and a program whose calls were all answered at once would never get there.
struct Answered {
    answer: Arc<Answer>,
    polled: bool,
}

impl Future for Answered {
    type Output = ToolReply;

    fn poll(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<ToolReply> {
        let first = !std::mem::replace(&mut self.polled, true);
        let mut state = self.answer.lock();
        if state.0.is_some() && first {
            DEFERRED.with_borrow_mut(|wakers| wakers.push(cx.waker().clone()));
            return Poll::Pending;
        }
        match state.0.take() {
            Some(reply) => Poll::Ready(reply),
            None => {
                state.1 = Some(cx.waker().clone());
                Poll::Pending
            }
        }
    }
}

struct Host {
    on_call: OnCall,
    data: HostData,
}

impl Host {
    fn start(
        &self,
        call_key: String,
        name: String,
        args_json: String,
    ) -> Result<Answered, ToolCallError> {
        if !Driving::here() {
            return Err(ToolCallError::Failed {
                reason: "the run has ended".to_owned(),
            });
        }
        let answer = Arc::new(Answer::default());
        let call = Box::new(Call::new(call_key, name, args_json, Arc::clone(&answer)));
        // Safety: the host keeps `on_call` and `data` valid until it frees the runtime, which it can't have done: it is
        // in an execute call on this thread. It owns the call from here on.
        unsafe { (self.on_call)(self.data.0, Box::into_raw(call)) };
        Ok(Answered {
            answer,
            polled: false,
        })
    }
}

#[async_trait::async_trait]
impl ToolHost for Host {
    async fn call(
        &self,
        call_key: String,
        name: String,
        args_json: String,
    ) -> Result<ToolReply, ToolCallError> {
        let answered = self.start(call_key, name, args_json)?;
        Ok(answered.await)
    }
}

struct Sink {
    on_snapshot: Option<OnSnapshot>,
    data: HostData,
}

impl SnapshotSink for Sink {
    fn save(&self, delivered: u64, bytes: Vec<u8>) {
        if let (Some(on_snapshot), true) = (self.on_snapshot, Driving::here()) {
            // Safety: as in `Host::start`; the bytes outlive the call.
            unsafe { on_snapshot(self.data.0, delivered, &Bytes::of(&bytes)) };
        }
    }
}

// ---------- Driving a run ----------

/// Marks the current thread as inside an execute call, the only place the host is called from.
///
/// psychoscript polls host code on the thread driving the run, also while the run computes on its worker thread, so a
/// run in progress always finds itself here. What doesn't is a durable run aborted while a snapshot was being taken:
/// koog-codemode drives it to its next stop on a thread of its own, after execute returned, when the host may have freed
/// what its callbacks use.
struct Driving;

thread_local! {
    /// How many execute calls this thread is in: a tool may run a program of its own.
    static DEPTH: Cell<usize> = const { Cell::new(0) };

    /// The calls of this thread's innermost run to wake once it has been polled, in order (see [`Answered`]).
    static DEFERRED: RefCell<Vec<Waker>> = const { RefCell::new(Vec::new()) };
}

impl Driving {
    fn enter() -> Self {
        DEPTH.set(DEPTH.get() + 1);
        Self
    }

    fn here() -> bool {
        DEPTH.get() > 0
    }
}

impl Drop for Driving {
    fn drop(&mut self) {
        DEPTH.set(DEPTH.get() - 1);
    }
}

fn drive(run: impl FnOnce() -> Outcome) -> *mut Outcome {
    let driving = Driving::enter();
    let outcome =
        catch_unwind(AssertUnwindSafe(run)).unwrap_or_else(|panic| Outcome::panicked(&*panic));
    drop(driving);
    Box::into_raw(Box::new(outcome))
}

/// Unparks a thread, remembering that it did: a run nested in a tool call parks the same thread and may take the
/// other's unpark, which alone would leave the outer run parked for good.
struct Unpark {
    thread: Thread,
    woken: AtomicBool,
}

impl Wake for Unpark {
    fn wake(self: Arc<Self>) {
        self.wake_by_ref();
    }

    fn wake_by_ref(self: &Arc<Self>) {
        self.woken.store(true, Ordering::Release);
        self.thread.unpark();
    }
}

fn block_on<F: Future>(future: F) -> F::Output {
    let mut future = pin!(future);
    let unpark = Arc::new(Unpark {
        thread: std::thread::current(),
        woken: AtomicBool::new(false),
    });
    let waker = Waker::from(Arc::clone(&unpark));
    let mut cx = Context::from_waker(&waker);
    // The run around this one, if a tool call made it, keeps its own.
    let outer = DEFERRED.take();
    loop {
        if let Poll::Ready(output) = future.as_mut().poll(&mut cx) {
            DEFERRED.set(outer);
            return output;
        }
        DEFERRED.take().into_iter().for_each(Waker::wake);
        while !unpark.woken.swap(false, Ordering::Acquire) {
            std::thread::park();
        }
    }
}
