//! The turn gate ([`Sequencer`] in ffi/rust/src/lib.rs) under generated programs and schedules: what
//! `delivery_order_tests` proves exhaustively for four calls and a few fixed programs, here for up to four chains of up to
//! three dependent calls, any delivery order they allow, and any release order and grouping into polls.

use koog_codemode_tear::{run_gated, Case, Key};
use tear_pbt::prelude::*;

/// A short label for how many polls a schedule spreads its results over.
fn batching(case: &Case) -> &'static str {
    match case.releases.len() {
        1 => "one poll",
        n if n == case.delivery.len() => "one result per poll",
        _ => "some polls take several results",
    }
}

#[tear_pbt::test]
fn gated_results_reach_the_program_in_seq_order_whatever_the_release_schedule() {
    property(Case::gen_answered(), |cx, case| {
        cx.collect(batching(&case));
        cx.collect(if case.releases_ahead() {
            "a result released before its call is made"
        } else {
            "every result released after its call"
        });
        let Some(outcome) = run_gated(&case) else {
            panic!("the run still waits after every result was released");
        };
        let value = outcome.unwrap_or_else(|error| panic!("the run failed: {error}"));
        prop_assert_eq!(value.log, case.log_for(&case.delivery));
    })
    .check();
}

#[tear_pbt::test]
fn the_release_schedule_is_not_observable() {
    property(Case::gen_answered(), |cx, case| {
        cx.collect(batching(&case));
        let one_per_poll = Case {
            releases: case.delivery.iter().map(|key| vec![*key]).collect::<Vec<Vec<Key>>>(),
            ..case.clone()
        };
        let reference = run_gated(&one_per_poll).expect("the reference run ends");
        let got = run_gated(&case).expect("the run ends");
        prop_assert_eq!(got, reference);
    })
    .check();
}
