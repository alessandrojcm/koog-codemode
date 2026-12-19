//! What a durable run's snapshots need around psychoscript's suspend and resume: the bytes a snapshot is stored as, the
//! random state they carry, the build they are pinned to, and the thread a suspend has to wait on.

use std::future::Future;
use std::sync::{Arc, Mutex, OnceLock};
use std::task::{Context, Poll, Wake, Waker};

use psychoscript::{ProgramOptions, RandomProvider, Runtime, Suspender};

use crate::{lock, RunFuture};

/// The psychoscript build this library's snapshots are pinned to: the `build` psychoscript writes in every snapshot's
/// header, and checks on resume. psychoscript doesn't export it, so it is read once from a saved session.
pub(crate) fn build_id() -> &'static str {
    static BUILD: OnceLock<String> = OnceLock::new();
    BUILD.get_or_init(|| {
        let (session, _) = Runtime::make().session("return {}", &ProgramOptions::new());
        session
            .save()
            .ok()
            .and_then(|state| state.0["header"]["build"].as_str().map(str::to_owned))
            // Never matches a stored snapshot's build, so every recovery replays; psychoscript checks the build again.
            .unwrap_or_else(|| "unknown".to_owned())
    })
}

/// A snapshot as stored: psychoscript's state with what it leaves out.
///
/// Layout: the 8 bytes `KCMSNAP1`, `delivered` as a little-endian u64, a byte that is 1 if a random state follows,
/// the random state as a little-endian u64 (zero when absent), then psychoscript's state bytes.
pub(crate) struct Envelope<'a> {
    /// How many results the run had received.
    pub delivered: u64,
    /// The state of the run's `Math.random` and `crypto`: psychoscript leaves the host's random source out of its
    /// snapshots, and a resumed run must draw what the original would have drawn next.
    pub random: Option<u64>,
    pub state: &'a [u8],
}

const MAGIC: &[u8; 8] = b"KCMSNAP1";
const HEADER: usize = MAGIC.len() + 8 + 1 + 8;

impl<'a> Envelope<'a> {
    pub fn encode(&self) -> Vec<u8> {
        let mut bytes = Vec::with_capacity(HEADER + self.state.len());
        bytes.extend_from_slice(MAGIC);
        bytes.extend_from_slice(&self.delivered.to_le_bytes());
        bytes.push(u8::from(self.random.is_some()));
        bytes.extend_from_slice(&self.random.unwrap_or(0).to_le_bytes());
        bytes.extend_from_slice(self.state);
        bytes
    }

    /// Reads [`Envelope::encode`]'s bytes, or says why they aren't a snapshot. The state itself is checked by
    /// psychoscript, which keeps a hash of it.
    pub fn decode(bytes: &'a [u8]) -> Result<Self, String> {
        let not_a_snapshot = || "the bytes are not a code mode snapshot".to_owned();
        if bytes.len() < HEADER || &bytes[..MAGIC.len()] != MAGIC {
            return Err(not_a_snapshot());
        }
        let u64_at = |at: usize| {
            bytes[at..at + 8]
                .try_into()
                .map(u64::from_le_bytes)
                .map_err(|_| not_a_snapshot())
        };
        let delivered = u64_at(MAGIC.len())?;
        let random = match bytes[MAGIC.len() + 8] {
            0 => None,
            1 => Some(u64_at(MAGIC.len() + 9)?),
            _ => return Err(not_a_snapshot()),
        };
        Ok(Self {
            delivered,
            random,
            state: &bytes[HEADER..],
        })
    }
}

/// `Math.random` and `crypto` from a seed: psychoscript's `SeededRandom` (SplitMix64), the same stream for the same
/// seed, but with a state the runtime can read for a snapshot and set on resume.
pub(crate) struct RunRandom(Arc<Mutex<u64>>);

impl RunRandom {
    pub fn new(state: Arc<Mutex<u64>>) -> Self {
        Self(state)
    }
}

/// SplitMix64's step, as `SeededRandom` takes it.
fn next_u64(state: &mut u64) -> u64 {
    *state = state.wrapping_add(0x9e37_79b9_7f4a_7c15);
    let mut z = *state;
    z = (z ^ (z >> 30)).wrapping_mul(0xbf58_476d_1ce4_e5b9);
    z = (z ^ (z >> 27)).wrapping_mul(0x94d0_49bb_1331_11eb);
    z ^ (z >> 31)
}

impl RandomProvider for RunRandom {
    fn fill_bytes(&self, out: &mut [u8]) -> Result<(), String> {
        let mut state = lock(&self.0);
        for chunk in out.chunks_mut(8) {
            let bytes = next_u64(&mut state).to_le_bytes();
            chunk.copy_from_slice(&bytes[..chunk.len()]);
        }
        Ok(())
    }
}

/// A suspend asked of a run. psychoscript's [`Suspender::suspend`] blocks until the run, polled elsewhere, answers it,
/// so it waits on a thread of its own, which wakes the run's driver once it has its answer.
pub(crate) struct SuspendRequest {
    /// `Some` once answered: `None` inside if the run stopped (or ended), else why psychoscript refused.
    answer: Arc<Mutex<Option<Option<String>>>>,
}

impl SuspendRequest {
    pub fn send(suspender: Suspender, waker: Waker) -> Self {
        let answer = Arc::new(Mutex::new(None));
        let answered = Arc::clone(&answer);
        let spawned = std::thread::Builder::new()
            .name("koog-codemode-suspend".to_owned())
            .spawn(move || {
                let refusal = suspender.suspend(None).err().map(|error| error.message);
                *lock(&answered) = Some(refusal);
                waker.wake();
            });
        if let Err(error) = spawned {
            *lock(&answer) = Some(Some(format!("no thread to suspend the run on: {error}")));
        }
        Self { answer }
    }

    /// Why the suspend was refused, once it was; `None` while it waits, or if the run stopped.
    pub fn refused(&self) -> Option<String> {
        lock(&self.answer).clone().flatten()
    }
}

/// Drives `program` to the end of its pending suspend on a thread of its own, then drops it: a run dropped while a
/// [`SuspendRequest`] waits would leave its thread waiting for good. The suspend stops the run at its next step
/// boundary, so this is quick and runs no more of the program.
pub(crate) fn finish_in_background(program: RunFuture) {
    let _ = std::thread::Builder::new()
        .name("koog-codemode-drop".to_owned())
        .spawn(move || drop(block_on(program)));
}

struct Unpark(std::thread::Thread);

impl Wake for Unpark {
    fn wake(self: Arc<Self>) {
        self.0.unpark();
    }

    fn wake_by_ref(self: &Arc<Self>) {
        self.0.unpark();
    }
}

fn block_on<F: Future>(future: F) -> F::Output {
    let mut future = std::pin::pin!(future);
    let waker = Waker::from(Arc::new(Unpark(std::thread::current())));
    let mut cx = Context::from_waker(&waker);
    loop {
        if let Poll::Ready(output) = future.as_mut().poll(&mut cx) {
            return output;
        }
        std::thread::park();
    }
}

#[cfg(test)]
mod tests {
    use psychoscript::SeededRandom;

    use super::*;

    #[test]
    fn run_random_draws_what_seeded_random_draws() {
        for seed in [0, 1, 42, u64::MAX] {
            let seeded = SeededRandom::new(seed);
            let ours = RunRandom::new(Arc::new(Mutex::new(seed)));
            for len in [8, 3, 16, 1, 24] {
                let (mut a, mut b) = (vec![0; len], vec![0; len]);
                seeded.fill_bytes(&mut a).unwrap();
                ours.fill_bytes(&mut b).unwrap();
                assert_eq!(a, b, "seed {seed}, {len} bytes");
            }
        }
    }

    #[test]
    fn an_envelope_reads_back_what_it_wrote() {
        let state = br#"{"some":"state"}"#;
        for random in [None, Some(7)] {
            let bytes = Envelope {
                delivered: 12,
                random,
                state,
            }
            .encode();
            let read = Envelope::decode(&bytes).unwrap();
            assert_eq!((read.delivered, read.random, read.state), (12, random, &state[..]));
        }
        assert!(Envelope::decode(b"KCMSNAP1").is_err());
        assert!(Envelope::decode(br#"{"format":4}"#).is_err());
    }

    #[test]
    fn the_build_is_psychoscripts() {
        assert!(build_id().starts_with("0.10.3+"), "{}", build_id());
    }
}
