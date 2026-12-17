//! Code mode for Koog: a model writes one JavaScript program that calls the agent's tools, and psychoscript runs it
//! confined, with no file system, network, process or timers. The only way out of the program is `tools.<name>(args)`,
//! which calls back into the JVM through [`ToolHost`].
//!
//! Everything crosses the FFI as JSON text, so this crate knows nothing about Koog's tool types: a tool's arguments
//! are the JSON object the program passed, and its result is whatever JSON the host returns.
//!
//! For a durable program run the host journals each result with a `seq`, its place in the delivery order, and this
//! crate releases results to the program in that order (see [`Sequencer`]), so a replay observes the same order.

use std::collections::HashMap;
use std::future::{poll_fn, Future};
use std::sync::{Arc, Mutex, MutexGuard};
use std::task::{Poll, Waker};

use psychoscript::{
    FixedClock, HostError, HostFunction, HostValue, Json, Limits, ProgramOptions, Runtime, SeededRandom,
};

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
    pub seq: Option<u64>,
    pub outcome: ToolOutcome,
}

/// The host side of `tools.<name>(args)`, implemented in Kotlin as a `suspend fun`.
#[uniffi::export(with_foreign)]
#[async_trait::async_trait]
pub trait ToolHost: Send + Sync {
    /// Runs tool `name` with `args_json`, a JSON object. `call_key` is `<runId>:<callId>`, where `callId` counts the
    /// run's host calls in the order the program makes them.
    async fn call(&self, call_key: String, name: String, args_json: String) -> Result<ToolReply, ToolCallError>;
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
    /// psychoscript's diagnostic kind, such as `ExecutionFailure` or `TimeoutExceeded`, or `Aborted` after
    /// [`CodeModeRuntime::abort`].
    pub kind: String,
    pub message: String,
}

/// A confined runtime whose programs see one global, `tools`, with a function per name in `tool_names`.
#[derive(uniffi::Object)]
pub struct CodeModeRuntime {
    runtime: Runtime,
    abort: Abort,
}

#[uniffi::export]
impl CodeModeRuntime {
    /// `timeout_ms` caps a run's active time: time spent waiting for a tool call does not count. With `determinism`,
    /// `Math.random` and `crypto` draw from its seed and `Date.now` always reads its start time; make a runtime per
    /// run, since runs share the random stream.
    #[uniffi::constructor]
    pub fn new(
        tool_names: Vec<String>,
        host: Arc<dyn ToolHost>,
        timeout_ms: Option<u64>,
        determinism: Option<Determinism>,
    ) -> Arc<Self> {
        let mut runtime = Runtime::make()
            .globals(move |_run| {
                // Per run: delivery order is counted within one run.
                let sequencer = Arc::new(Sequencer::default());
                let tools = tool_names.iter().map(|name| {
                    let function = tool_function(name.clone(), Arc::clone(&host), Arc::clone(&sequencer));
                    (name.clone(), HostValue::from(function))
                });
                [("tools", HostValue::object(tools))]
            })
            .limits(Limits {
                timeout_ms,
                ..Limits::default()
            });
        if let Some(determinism) = determinism {
            // Milliseconds since 1970 are exact in an f64 for the next 285,000 years.
            let start = determinism.start_epoch_ms as f64;
            runtime = runtime
                .random(SeededRandom::new(determinism.seed))
                .clock(FixedClock::utc(start));
        }
        Arc::new(Self {
            runtime,
            abort: Abort::default(),
        })
    }

    /// Compiles and runs `code`. Top-level `await` and `return` are allowed; a syntax error is a failed outcome, not
    /// an exception. `run_id` names the run's call keys; a random one by default.
    pub async fn execute(&self, code: String, run_id: Option<String>) -> ProgramOutcome {
        let options = match run_id {
            Some(id) => ProgramOptions::new().run_id(id),
            None => ProgramOptions::new(),
        };
        let mut program = std::pin::pin!(self.runtime.execute_async(code.as_str(), &options));
        // Dropping the program drops its pending host calls with it.
        let finished = poll_fn(|cx| {
            if self.abort.requested(cx.waker()) {
                return Poll::Ready(None);
            }
            program.as_mut().poll(cx).map(Some)
        })
        .await;
        match finished {
            None => failed("Aborted", "the host aborted the run".to_owned()),
            Some(Ok(outcome)) => {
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
            Some(Err(interrupted)) => failed("Interrupted", interrupted.to_string()),
        }
    }

    /// Ends the run [`execute`](Self::execute) is driving, or the next one, at once: its pending host calls are
    /// dropped and it returns an `Aborted` outcome. Cancelling the JVM coroutine that awaits `execute` does not stop
    /// the run by itself; this does.
    pub fn abort(&self) {
        self.abort.request();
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

/// An async host function: the program gets a promise, so independent calls run concurrently under `Promise.all`.
fn tool_function(name: String, host: Arc<dyn ToolHost>, sequencer: Arc<Sequencer>) -> HostFunction {
    HostFunction::new_async(move |args, call| {
        let name = name.clone();
        let host = Arc::clone(&host);
        let sequencer = Arc::clone(&sequencer);
        let call_key = call.key();
        async move {
            let args_json = match args.first().map(HostValue::to_json) {
                None | Some(Some(Json::Null)) => "{}".to_owned(),
                Some(Some(object @ Json::Object(_))) => object.to_string(),
                Some(_) => {
                    let message = format!("tools.{name} takes one object of named arguments");
                    return Err(HostError::named("TypeError", message).into());
                }
            };
            let reply = host
                .call(call_key, name, args_json)
                .await
                .map_err(|error| HostValue::from(HostError::new(error.to_string())))?;
            let result = match reply.outcome {
                ToolOutcome::Success { value_json } => serde_json::from_str::<Json>(&value_json)
                    .map(|value| HostValue::from_json(&value))
                    .map_err(|error| HostValue::from(HostError::new(format!("tool returned invalid JSON: {error}")))),
                ToolOutcome::Failure { reason } => Err(HostValue::from(HostError::new(reason))),
            };
            if let Some(seq) = reply.seq {
                // The last await: the poll that takes this turn also returns the result, so the run receives results
                // in exactly the order the turns are taken.
                sequencer.turn(seq).await;
            }
            result
        }
    })
}

/// Releases a run's results in `seq` order.
///
/// psychoscript polls the futures of the host calls that were woken since its last poll, in the order they were
/// woken, and queues the finished ones for the program in the order they finish. Two results the JVM hands back at
/// nearly the same time may wake their futures in either order, from different threads, so the order the host
/// answered in is not the order the program would see. Instead, a call's future finishes only on its turn: the poll in
/// which result `n` finishes moves the turn to `n + 1` and wakes that call, so result `n + 1` can finish no earlier than
/// in the same or a later poll, after `n` in the queue. The program therefore observes results in `seq` order.
#[derive(Default)]
struct Sequencer {
    state: Mutex<Turns>,
}

#[derive(Default)]
struct Turns {
    next: u64,
    waiting: HashMap<u64, Waker>,
}

impl Sequencer {
    fn lock(&self) -> MutexGuard<'_, Turns> {
        self.state.lock().unwrap_or_else(std::sync::PoisonError::into_inner)
    }

    /// Ready when it is `seq`'s turn, taking it.
    fn turn(&self, seq: u64) -> impl Future<Output = ()> + '_ {
        poll_fn(move |cx| {
            let mut turns = self.lock();
            if seq > turns.next {
                turns.waiting.insert(seq, cx.waker().clone());
                return Poll::Pending;
            }
            // A seq below the turn would be the host's mistake; letting it through keeps the run from hanging.
            if seq == turns.next {
                turns.next += 1;
                let next = turns.next;
                if let Some(waker) = turns.waiting.remove(&next) {
                    waker.wake();
                }
            }
            Poll::Ready(())
        })
    }
}

/// A request to end a run, checked each time the run is polled.
#[derive(Default)]
struct Abort {
    state: Mutex<(bool, Option<Waker>)>,
}

impl Abort {
    fn lock(&self) -> MutexGuard<'_, (bool, Option<Waker>)> {
        self.state.lock().unwrap_or_else(std::sync::PoisonError::into_inner)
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
