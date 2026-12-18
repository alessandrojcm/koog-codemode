//! Keeps threads this library doesn't own from holding the JVM open.
//!
//! UniFFI's JNI scaffolding calls into the JVM from whichever thread wakes a future the JVM awaits or calls a callback
//! interface, attaching that thread with `AttachCurrentThread` if it isn't attached yet: as a non-daemon thread, never
//! detached. Threads psychoscript and this crate start (its timer, its offload worker, the snapshot threads in
//! [`crate::snapshots`]) do both, and each one the JVM then waits for when `main` returns; one that ends while still
//! attached leaves the JVM waiting for good.
//!
//! So before any of them reaches the scaffolding, [`attach`] attaches it as a daemon, detaching it when it ends; the
//! scaffolding's `AttachCurrentThread` then finds it attached and leaves it as it is. Every way in is covered here:
//! [`DaemonWakes`] for the wakes of an exported future, and [`DaemonHost`] and [`DaemonSink`] for the callback
//! interfaces, including the drop that releases their JVM object.

use std::cell::Cell;
use std::ffi::c_void;
use std::future::Future;
use std::pin::Pin;
use std::sync::atomic::{AtomicPtr, Ordering};
use std::sync::Arc;
use std::task::{Context, Poll, Wake, Waker};

use uniffi_bindgen_kotlin_jni_runtime::{jclass, JNIEnv, JavaVM, JNI_OK};

use crate::{SnapshotSink, ToolCallError, ToolHost, ToolReply};

/// The JVM that loaded the library: the scaffolding keeps its own copy private.
static JVM: AtomicPtr<JavaVM> = AtomicPtr::new(std::ptr::null_mut());

/// Called by `NativeLibrary.load()` once it has loaded the library. Until then, as in the crate's own tests, there is
/// no JVM and [`attach`] does nothing.
#[no_mangle]
unsafe extern "system" fn Java_dev_alessandrojcm_codemode_ffi_NativeLibrary_registerJvm(env: *mut JNIEnv, _: jclass) {
    let mut jvm: *mut JavaVM = std::ptr::null_mut();
    // Safety: the JVM calls this with a valid JNIEnv for the current thread.
    if unsafe { ((**env).v1_2.GetJavaVM)(env, &mut jvm) } == JNI_OK {
        JVM.store(jvm, Ordering::Release);
    }
}

thread_local! {
    /// Detaches the thread when it ends, if [`attach`] attached it.
    static ATTACHED: Detach = const { Detach(Cell::new(std::ptr::null_mut())) };
}

struct Detach(Cell<*mut JavaVM>);

impl Drop for Detach {
    fn drop(&mut self) {
        let jvm = self.0.get();
        if !jvm.is_null() {
            // Safety: `attach` attached this thread to `jvm`, and a thread ending has no Java frames.
            let _ = unsafe { ((**jvm).v1_2.DetachCurrentThread)(jvm) };
        }
    }
}

/// Attaches the current thread to the JVM as a daemon, unless it is attached already (a JVM thread is), so that the
/// scaffolding's own attach finds it attached. A thread that can no longer detach itself when it ends, because its
/// thread-locals are going, is attached all the same: a daemon left attached doesn't keep the JVM running.
pub(crate) fn attach() {
    let jvm = JVM.load(Ordering::Acquire);
    if jvm.is_null() {
        return;
    }
    let mut env: *mut c_void = std::ptr::null_mut();
    // Safety: `jvm` came from the JVM, which outlives every call into this library.
    unsafe {
        if ((**jvm).v1_2.GetEnv)(jvm, &mut env, uniffi_bindgen_kotlin_jni_runtime::JNI_VERSION_1_2) == JNI_OK {
            return;
        }
        if ((**jvm).v1_4.AttachCurrentThreadAsDaemon)(jvm, &mut env, std::ptr::null_mut()) != JNI_OK {
            // The scaffolding's attach fails too, and says so.
            return;
        }
    }
    let _ = ATTACHED.try_with(|attached| attached.0.set(jvm));
}

/// A future whose wakes first [`attach`] the waking thread: the waker the scaffolding gives an exported future resumes
/// the JVM coroutine awaiting it on the waking thread, which may be psychoscript's timer or offload worker.
pub(crate) struct DaemonWakes<F> {
    future: Pin<Box<F>>,
    /// The waker last polled with, and the one wrapping it.
    waker: Option<(Waker, Waker)>,
}

impl<F: Future> DaemonWakes<F> {
    pub fn new(future: F) -> Self {
        Self {
            future: Box::pin(future),
            waker: None,
        }
    }
}

impl<F: Future> Future for DaemonWakes<F> {
    type Output = F::Output;

    fn poll(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<F::Output> {
        let this = &mut *self;
        let waker = match &this.waker {
            Some((inner, wrapped)) if inner.will_wake(cx.waker()) => wrapped.clone(),
            _ => {
                let wrapped = Waker::from(Arc::new(AttachThenWake(cx.waker().clone())));
                this.waker = Some((cx.waker().clone(), wrapped.clone()));
                wrapped
            }
        };
        this.future.as_mut().poll(&mut Context::from_waker(&waker))
    }
}

struct AttachThenWake(Waker);

impl Wake for AttachThenWake {
    fn wake(self: Arc<Self>) {
        self.wake_by_ref();
    }

    fn wake_by_ref(self: &Arc<Self>) {
        attach();
        self.0.wake_by_ref();
    }
}

/// A [`ToolHost`] whose calls, and the drop that releases it, [`attach`] the thread first: a program's calls start on
/// whichever thread runs it.
pub(crate) struct DaemonHost(pub Arc<dyn ToolHost>);

#[async_trait::async_trait]
impl ToolHost for DaemonHost {
    async fn call(&self, call_key: String, name: String, args_json: String) -> Result<ToolReply, ToolCallError> {
        // The JVM is called in the first poll, on the thread this runs on.
        attach();
        self.0.call(call_key, name, args_json).await
    }
}

impl Drop for DaemonHost {
    fn drop(&mut self) {
        attach();
    }
}

/// A [`SnapshotSink`] whose saves, and the drop that releases it, [`attach`] the thread first.
pub(crate) struct DaemonSink(pub Arc<dyn SnapshotSink>);

impl SnapshotSink for DaemonSink {
    fn save(&self, delivered: u64, bytes: Vec<u8>) {
        attach();
        self.0.save(delivered, bytes);
    }
}

impl Drop for DaemonSink {
    fn drop(&mut self) {
        attach();
    }
}
