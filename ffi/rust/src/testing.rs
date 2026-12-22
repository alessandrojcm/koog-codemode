//! What tests outside this crate need to drive runs by hand, as this crate's own tests do: a runtime that never moves
//! compute to a worker thread, so the test decides what each poll of a run does, and whether a durable run waits for a
//! suspend to be answered. Compiled only with the `testing` feature, which the tear tests in `tear/rust` turn on; the
//! library itself never does.

use std::sync::atomic::Ordering;
use std::sync::Arc;

use crate::{CodeModeRuntime, Determinism, RuntimeLimits, ToolHost};

/// [`CodeModeRuntime::new`] with only a wall-clock `timeout_ms` and `max_tool_calls`, and offload off: every poll of a
/// run computes on the polling thread.
pub fn in_place_runtime(
    tool_names: Vec<String>,
    host: Arc<dyn ToolHost>,
    timeout_ms: Option<u64>,
    max_tool_calls: Option<u64>,
    determinism: Option<Determinism>,
) -> Arc<CodeModeRuntime> {
    let limits = RuntimeLimits {
        max_tool_calls,
        ..RuntimeLimits::timeout(timeout_ms)
    };
    CodeModeRuntime::make(tool_names, host, limits, determinism, false)
}

/// Whether a durable run of `runtime` has asked for a suspend that hasn't been answered yet: its answer wakes the run
/// from another thread, so a test polling by hand waits for that wake instead of taking the run as waiting on the host.
pub fn suspend_pending(runtime: &CodeModeRuntime) -> bool {
    runtime.suspend_pending.load(Ordering::SeqCst)
}
