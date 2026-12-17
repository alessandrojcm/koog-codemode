//! Code mode for Koog: a model writes one JavaScript program that calls the agent's tools, and psychoscript runs it
//! confined, with no file system, network, process or timers. The only way out of the program is `tools.<name>(args)`,
//! which calls back into the JVM through [`ToolHost`].
//!
//! Everything crosses the FFI as JSON text, so this crate knows nothing about Koog's tool types: a tool's arguments
//! are the JSON object the program passed, and its result is whatever JSON the host returns.

use std::sync::Arc;

use psychoscript::{HostError, HostFunction, HostValue, Json, Limits, ProgramOptions, Runtime};

// The JNI scaffolding build.rs generates from this crate's exports.
include!(concat!(env!("OUT_DIR"), "/uniffi_bindgen_kotlin_jni.uniffi.rs"));

/// Why a tool call failed. The program sees it as a thrown `Error` with `reason` as its message, which it may catch.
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

/// The host side of `tools.<name>(args)`, implemented in Kotlin as a `suspend fun`.
#[uniffi::export(with_foreign)]
#[async_trait::async_trait]
pub trait ToolHost: Send + Sync {
    /// Runs tool `name` with `args_json`, a JSON object, and returns its result as JSON.
    async fn call(&self, name: String, args_json: String) -> Result<String, ToolCallError>;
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
    /// psychoscript's diagnostic kind, such as `ExecutionFailure` or `TimeoutExceeded`.
    pub kind: String,
    pub message: String,
}

/// A confined runtime whose programs see one global, `tools`, with a function per name in `tool_names`.
#[derive(uniffi::Object)]
pub struct CodeModeRuntime {
    runtime: Runtime,
}

#[uniffi::export]
impl CodeModeRuntime {
    /// `timeout_ms` caps a run's active time: time spent waiting for a tool call does not count.
    #[uniffi::constructor]
    pub fn new(tool_names: Vec<String>, host: Arc<dyn ToolHost>, timeout_ms: Option<u64>) -> Arc<Self> {
        let runtime = Runtime::make()
            .globals(move |_run| {
                let tools = tool_names
                    .iter()
                    .map(|name| (name.clone(), HostValue::from(tool_function(name.clone(), Arc::clone(&host)))));
                [("tools", HostValue::object(tools))]
            })
            .limits(Limits {
                timeout_ms,
                ..Limits::default()
            });
        Arc::new(Self { runtime })
    }

    /// Compiles and runs `code`. Top-level `await` and `return` are allowed; a syntax error is a failed outcome, not
    /// an exception.
    pub async fn execute(&self, code: String) -> ProgramOutcome {
        match self.runtime.execute_async(code.as_str(), &ProgramOptions::default()).await {
            Ok(outcome) => {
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
            Err(interrupted) => ProgramOutcome {
                value_json: None,
                error: Some(ProgramError {
                    kind: "Interrupted".to_owned(),
                    message: interrupted.to_string(),
                }),
                logs: Vec::new(),
            },
        }
    }
}

/// An async host function: the program gets a promise, so independent calls run concurrently under `Promise.all`.
fn tool_function(name: String, host: Arc<dyn ToolHost>) -> HostFunction {
    HostFunction::new_async(move |args, _call| {
        let name = name.clone();
        let host = Arc::clone(&host);
        async move {
            let args_json = match args.first().map(HostValue::to_json) {
                None | Some(Some(Json::Null)) => "{}".to_owned(),
                Some(Some(object @ Json::Object(_))) => object.to_string(),
                Some(_) => {
                    let message = format!("tools.{name} takes one object of named arguments");
                    return Err(HostError::named("TypeError", message).into());
                }
            };
            let result = host
                .call(name, args_json)
                .await
                .map_err(|error| HostValue::from(HostError::new(error.to_string())))?;
            let value: Json = serde_json::from_str(&result)
                .map_err(|error| HostValue::from(HostError::new(format!("tool returned invalid JSON: {error}"))))?;
            Ok(HostValue::from_json(&value))
        }
    })
}
