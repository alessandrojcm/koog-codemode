//! Durable runs ([`CodeModeRuntime::execute_durable`]) under generated programs and schedules, against a journaling host
//! that behaves as the Kotlin journal does: the order results reach the program, stall detection on valid and broken
//! replays, and recovering from any snapshot after a crash at any point. `durable_tests` in ffi/rust covers each of
//! these for one fixed program and schedule.

use std::collections::HashSet;

use koog_codemode::{Divergence, DurableOutcome, ResumePoint, RunStart};
use koog_codemode_tear::{
    journal_of, new_journal, records, value, AbortAt, Case, Journal, Key, Process, Record, Value,
};
use tear_pbt::prelude::*;

/// The journal's records as the program logs them.
fn logged(case: &Case, journal: &Journal) -> Vec<String> {
    let order: Vec<Key> = records(journal).iter().map(|record| record.key).collect();
    case.log_for(&order)
}

/// Runs `case` live to the end on a fresh journal, releasing its schedule, with no snapshots.
fn run_live(case: &Case) -> (Journal, Value) {
    let journal = new_journal();
    let process = Process::new(&journal, &case.failing);
    let outcome = process
        .run(&case.program, process.options(None, None), &case.releases)
        .expect("the run ends once every result is released");
    let value = value(&outcome.outcome).unwrap_or_else(|error| panic!("the run failed: {error}"));
    (journal, value)
}

/// What the program gives when it receives `journal`'s results one per poll, uninterrupted, on a fresh journal.
fn uninterrupted(case: &Case, journal: &Journal) -> Value {
    let order: Vec<Vec<Key>> = records(journal).iter().map(|record| vec![record.key]).collect();
    run_live(&Case {
        releases: order,
        ..case.clone()
    })
    .1
}

fn assert_each_call_ran_once(case: &Case, ran: &[Key]) {
    let distinct: HashSet<&Key> = ran.iter().collect();
    prop_assert_eq!(distinct.len(), ran.len(), "a call ran live twice: {ran:?}");
    prop_assert_eq!(distinct.len(), case.delivery.len(), "not every call ran: {ran:?}");
}

#[tear_pbt::test]
fn a_live_durable_run_receives_its_results_in_journal_order() {
    property(Case::gen(), |cx, case| {
        cx.collect(if case.releases_ahead() {
            "a result released before its call is made"
        } else {
            "every result released after its call"
        });
        let journal = new_journal();
        let process = Process::new(&journal, &case.failing);
        let outcome = process
            .run(&case.program, process.options(None, None), &case.releases)
            .expect("the run ends once every result is released");
        prop_assert!(outcome.divergence.is_none(), "{:?}", outcome.divergence);
        let value = value(&outcome.outcome).unwrap_or_else(|error| panic!("the run failed: {error}"));
        prop_assert_eq!(value.log, logged(&case, &journal));
        assert_each_call_ran_once(&case, &process.host.ran());
    })
    .check();
}

#[tear_pbt::test]
fn a_replay_of_a_valid_journal_prefix_never_stalls() {
    // A crash after `prefix` results were journaled: the recovery replays them, then goes on live.
    let gen = gens::tuple((Case::gen_with_recovery(), gens::usize_range(0..=12)));
    property(gen, |cx, ((case, again), prefix)| {
        let (journal, original) = run_live(&case);
        let prefix = prefix % (records(&journal).len() + 1);
        cx.collect(match prefix {
            0 => "nothing journaled",
            n if n == records(&journal).len() => "everything journaled",
            _ => "a prefix journaled",
        });
        let journal = journal_of(records(&journal)[..prefix].to_vec());
        let process = Process::new(&journal, &case.failing);
        let outcome = process
            .run(&case.program, process.options(Some(2), None), &again)
            .expect("the recovery ends once every result is released");
        prop_assert!(
            outcome.divergence.is_none(),
            "a valid replay diverged: {:?}",
            outcome.divergence
        );
        let value = value(&outcome.outcome).unwrap_or_else(|error| panic!("the recovery failed: {error}"));
        prop_assert_eq!(&value.log, &logged(&case, &journal));
        prop_assert_eq!(value.log[..prefix].to_vec(), original.log[..prefix].to_vec());
        prop_assert_eq!(process.host.ran().len(), case.delivery.len() - prefix);
    })
    .check();
}

/// How a valid journal is broken.
#[derive(Clone, Debug)]
enum Break {
    /// A record of a call the program never makes, put in at this place.
    Phantom(usize),
    /// The record at this place swapped with a later record of the same chain.
    Swap(usize),
}

#[tear_pbt::test]
fn a_replay_of_a_broken_journal_always_fails_as_stalled_where_it_breaks() {
    let gen = gens::tuple((
        Case::gen_with_recovery(),
        gens::one_of([
            gens::usize_range(0..=11).map(Break::Phantom),
            gens::usize_range(0..=11).map(Break::Swap),
        ]),
    ));
    property(gen, |cx, ((case, again), broken)| {
        let (journal, _) = run_live(&case);
        let mut records = records(&journal);
        let at = match broken {
            Break::Phantom(at) => {
                let at = at.min(records.len() - 1);
                cx.collect("phantom record");
                records.insert(
                    at,
                    Record {
                        call_id: 1_000,
                        key: Key { chain: 99, index: 0 },
                        result: Ok("\"phantom\"".to_owned()),
                    },
                );
                at
            }
            Break::Swap(at) => {
                // The first record from `at` on, wrapping around, that has a later record of its chain.
                let later_of_chain = |from: usize| {
                    (from + 1..records.len()).find(|&other| records[other].key.chain == records[from].key.chain)
                };
                let swap = (0..records.len())
                    .map(|offset| (at + offset) % records.len())
                    .find_map(|from| later_of_chain(from).map(|later| (from, later)));
                assume!(swap.is_some());
                let (at, later) = swap.expect("a pair to swap");
                cx.collect("same-chain swap");
                records.swap(at, later);
                at
            }
        };
        let journal = journal_of(records);
        let process = Process::new(&journal, &case.failing);
        let outcome = process
            .run(&case.program, process.options(None, None), &again)
            .expect("the replay ends instead of waiting");
        let waiting_for = match outcome.divergence {
            Some(Divergence::Stalled { waiting_for }) => waiting_for,
            other => panic!("expected a stall at {at}, got {other:?}: {:?}", outcome.outcome),
        };
        prop_assert_eq!(waiting_for, at as u64);
        prop_assert_eq!(
            outcome.outcome.error.map(|error| error.kind).as_deref(),
            Some("ReplayDiverged")
        );
        prop_assert!(process.host.ran().is_empty());
    })
    .check();
}

#[tear_pbt::test]
fn recovering_from_any_snapshot_after_a_crash_gives_the_uninterrupted_result() {
    let gen = gens::tuple((
        Case::gen_with_recovery(),
        gens::usize_range(0..=12),
        gens::u64_range(1..=3),
        gens::usize_range(0..=11),
    ));
    property(gen, |cx, ((case, again), crash_after, every, pick)| {
        let journal = new_journal();
        let first = Process::new(&journal, &case.failing);
        // Fewer batches than the schedule has, so at least one call is never answered and the run can't end first;
        // shrinking toward the latest crash, after which the most snapshots were taken.
        let batches = &case.releases[..case.releases.len() - 1 - crash_after % case.releases.len()];
        let crashed = first.run(&case.program, first.options(Some(every), None), batches);
        prop_assert!(
            crashed.is_none(),
            "the run ended with a call never answered: {crashed:?}"
        );
        let taken = first.snapshots.delivered();
        let resume = (!taken.is_empty()).then(|| first.snapshots.get(pick % taken.len()));
        cx.collect(if resume.is_some() {
            "resumed from a snapshot"
        } else {
            "replayed from the start"
        });
        let resumed_at = resume.as_ref().map(|point| point.delivered);
        let second = Process::new(&journal, &case.failing);
        let outcome = second
            .run(&case.program, second.options(Some(every), resume), &again)
            .expect("the recovery ends once every result is released");
        prop_assert!(outcome.divergence.is_none(), "{:?}", outcome.divergence);
        match resumed_at {
            Some(delivered) => prop_assert!(
                matches!(outcome.start, RunStart::FromSnapshot { delivered: d } if d == delivered),
                "{:?}",
                outcome.start
            ),
            None => prop_assert!(matches!(outcome.start, RunStart::FromStart), "{:?}", outcome.start),
        }
        let value = value(&outcome.outcome).unwrap_or_else(|error| panic!("the recovery failed: {error}"));
        prop_assert_eq!(&value.log, &logged(&case, &journal));
        prop_assert_eq!(&value, &uninterrupted(&case, &journal));
        let mut ran = first.host.ran();
        ran.extend(second.host.ran());
        assert_each_call_ran_once(&case, &ran);
    })
    .check();
}

/// Checks a recovery that ran to the end: it didn't diverge, started where it was told, received the journal's results in
/// its order, and gives what an uninterrupted run with that order gives; and across every process, each call ran once.
fn assert_recovered(case: &Case, journal: &Journal, outcome: DurableOutcome, resumed_at: Option<u64>, ran: &[Key]) {
    prop_assert!(
        outcome.divergence.is_none(),
        "{:?}: {:?}",
        outcome.divergence,
        outcome.outcome
    );
    match resumed_at {
        Some(delivered) => prop_assert!(
            matches!(outcome.start, RunStart::FromSnapshot { delivered: d } if d == delivered),
            "{:?}",
            outcome.start
        ),
        None => prop_assert!(matches!(outcome.start, RunStart::FromStart), "{:?}", outcome.start),
    }
    let value = value(&outcome.outcome).unwrap_or_else(|error| panic!("the recovery failed: {error}"));
    prop_assert_eq!(&value.log, &logged(case, journal));
    prop_assert_eq!(&value, &uninterrupted(case, journal));
    assert_each_call_ran_once(case, ran);
}

#[tear_pbt::test]
fn surviving_several_crashes_from_any_snapshot_gives_the_uninterrupted_result() {
    // Up to three crashes, each after a drawn number of its own release batches, then a process that runs to the end.
    // Each recovery resumes from any snapshot any earlier process took, or from the start.
    let gen = gens::tuple((
        Case::gen_with_recoveries(3),
        gens::vec(gens::usize_range(0..=12), 3),
        gens::vec(gens::usize_range(0..=12), 3),
        gens::vec(gens::option(gens::u64_range(1..=3)), 4),
    ));
    property(gen, |cx, ((case, recoveries), crashes, picks, everies)| {
        let journal = new_journal();
        let mut schedules = vec![case.releases.clone()];
        schedules.extend(recoveries);
        let mut snapshots: Vec<ResumePoint> = Vec::new();
        let mut ran: Vec<Key> = Vec::new();
        let mut resume: Option<ResumePoint> = None;
        for (n, batches) in schedules.iter().enumerate() {
            let process = Process::new(&journal, &case.failing);
            let resumed_at = resume.as_ref().map(|point| point.delivered);
            let last = n == schedules.len() - 1;
            let upto = if last {
                batches.len()
            } else {
                batches.len() - 1 - crashes[n] % batches.len()
            };
            let outcome = process.run(
                &case.program,
                process.options(everies[n], resume.take()),
                &batches[..upto],
            );
            ran.extend(process.host.ran());
            snapshots.extend(process.snapshots.all());
            match outcome {
                Some(outcome) => {
                    // A recovery may end without every release: the calls its snapshot covers are never made again.
                    cx.collect(format!("ended in process {}", n + 1));
                    assert_recovered(&case, &journal, outcome, resumed_at, &ran);
                    return;
                }
                None => prop_assert!(!last, "the last process still waits after every result was released"),
            }
            resume = match picks.get(n) {
                Some(&pick) if pick < 12 && !snapshots.is_empty() => {
                    let point = &snapshots[pick % snapshots.len()];
                    Some(ResumePoint {
                        delivered: point.delivered,
                        bytes: point.bytes.clone(),
                    })
                }
                _ => None,
            };
        }
    })
    .check();
}

#[tear_pbt::test]
fn a_call_limit_holds_across_a_crash() {
    // The limit counts calls by call id, so a recovery, from a snapshot or from the start, must neither run a call past
    // the limit nor refuse one under it. Where the refusals land among the results is not fixed: they take no turn.
    let gen = gens::tuple((
        Case::gen_with_recovery(),
        gens::usize_range(0..=12),
        gens::u64_range(0..=12),
        gens::option(gens::u64_range(1..=3)),
        gens::usize_range(0..=11),
    ));
    property(gen, |cx, ((case, again), crash_after, limit, every, pick)| {
        let total = case.delivery.len();
        let limit = limit % (total as u64 + 1);
        let limited = |journal: &Journal| Process::limited(journal, &case.failing, Some(limit));
        let journal = new_journal();
        let first = limited(&journal);
        let batches = &case.releases[..case.releases.len() - 1 - crash_after % case.releases.len()];
        // It may end before the crash, if it was refused the calls that are never answered.
        let crashed = first.run(&case.program, first.options(every, None), batches);
        let mut ran = first.host.ran();
        let taken = first.snapshots.delivered();
        let outcome = match crashed {
            Some(outcome) => {
                cx.collect("ended before the crash");
                outcome
            }
            None => {
                let resume = (!taken.is_empty()).then(|| first.snapshots.get(pick % taken.len()));
                cx.collect(if resume.is_some() {
                    "resumed from a snapshot"
                } else {
                    "replayed from the start"
                });
                let second = limited(&journal);
                let outcome = second
                    .run(&case.program, second.options(every, resume), &again)
                    .expect("the recovery ends once every result is released");
                ran.extend(second.host.ran());
                outcome
            }
        };
        prop_assert!(outcome.divergence.is_none(), "{:?}", outcome.divergence);
        let got = value(&outcome.outcome).unwrap_or_else(|error| panic!("the run failed: {error}"));
        let distinct: HashSet<&Key> = ran.iter().collect();
        prop_assert_eq!(distinct.len(), ran.len(), "a call ran live twice: {ran:?}");
        prop_assert_eq!(ran.len() as u64, limit, "not every call under the limit ran: {ran:?}");
        prop_assert_eq!(got.log.len(), total, "a call neither ran nor was refused: {:?}", got.log);

        let results: Vec<String> = got.log.into_iter().filter(|entry| !entry.contains("more than")).collect();
        prop_assert_eq!(results, logged(&case, &journal));
    })
    .check();
}

#[tear_pbt::test]
fn an_abort_ends_the_run_at_once_and_loses_nothing_journaled() {
    let gen = gens::tuple((
        Case::gen_with_recovery(),
        gens::usize_range(0..=12),
        gens::option(gens::u64_range(1..=3)),
        gens::option(gens::usize_range(0..=11)),
        gens::bool(),
    ));
    property(gen, |cx, ((case, again), abort_after, every, pick, one_poll)| {
        let at = if one_poll { AbortAt::OnePoll } else { AbortAt::Waiting };
        let journal = new_journal();
        let first = Process::new(&journal, &case.failing);
        let batches = &case.releases[..case.releases.len() - abort_after % case.releases.len()];
        let (outcome, aborted) = first
            .run_aborted(&case.program, first.options(every, None), batches, at)
            .expect("an aborted run ends on its next poll");
        if !aborted {
            cx.collect("ended before the abort");
            assert_recovered(&case, &journal, outcome, None, &first.host.ran());
            return;
        }
        cx.collect(match at {
            AbortAt::Waiting => "aborted while it waited",
            AbortAt::OnePoll => "aborted after one poll",
        });
        prop_assert_eq!(outcome.outcome.error.map(|error| error.kind).as_deref(), Some("Aborted"));

        let taken = first.snapshots.all();
        let resume = pick
            .filter(|_| !taken.is_empty())
            .map(|pick| first.snapshots.get(pick % taken.len()));
        let resumed_at = resume.as_ref().map(|point| point.delivered);
        let second = Process::new(&journal, &case.failing);
        let outcome = second
            .run(&case.program, second.options(every, resume), &again)
            .expect("the recovery ends once every result is released");
        let mut ran = first.host.ran();
        ran.extend(second.host.ran());
        assert_recovered(&case, &journal, outcome, resumed_at, &ran);
    })
    .check();
}
