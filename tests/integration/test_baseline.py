"""
Unit tests for the retrieval baseline (snapshot and comparison) and for what counts as
a relevant source. No network.
"""

from __future__ import annotations

import copy

import pytest

import baseline
import metrics


def query(question, hit=None, rr=None, recall=None, abstention=None):
    return {
        "question": question,
        "quality_metrics": {
            "retrieval": {"hit_at_k": hit, "mrr": rr, "context_recall": recall, "k": 5},
            "generation": {"abstention_correct": abstention},
        },
    }


def report(*queries, suite="Golden"):
    return {"suites": [{"name": suite, "queries": list(queries)}]}


FOUND = query("found?", hit=True, rr=1.0, recall=1.0, abstention=True)
SECOND = query("second?", hit=True, rr=0.5, recall=0.5, abstention=True)
MISSED = query("missed?", hit=False, rr=0.0, recall=0.0, abstention=True)
ABSENT = query("absent?", abstention=True)


def snap(*queries):
    return baseline.snapshot(report(*queries), "abc1234")


def test_snapshot_keys_questions_by_suite_and_text_and_records_the_commit():
    taken = snap(FOUND, ABSENT)
    assert taken["commit"] == "abc1234"
    assert set(taken["questions"]) == {"Golden :: found?", "Golden :: absent?"}
    assert taken["questions"]["Golden :: found?"] == {
        "hit": True, "reciprocal_rank": 1.0, "recall": 1.0, "abstention_correct": True,
    }


def test_snapshot_leaves_out_a_question_nothing_was_measured_for():
    unmeasured = {"question": "behaviour only", "quality_metrics": None}
    assert set(snap(FOUND, unmeasured, query("no fields"))["questions"]) == {"Golden :: found?"}


def test_aggregates_average_only_the_questions_that_have_the_measure():
    taken = snap(FOUND, SECOND, MISSED, ABSENT)["aggregates"]
    assert taken == {
        "hit_at_k": round(2 / 3, 3), "mrr": 0.5, "context_recall": 0.5, "abstention_correct": 1.0, "questions": 4,
    }


def test_a_run_equal_to_the_baseline_has_no_regressions_and_no_notes():
    assert baseline.compare(snap(FOUND, SECOND, MISSED, ABSENT), snap(FOUND, SECOND, MISSED, ABSENT)) == ([], [])


def test_a_question_that_lost_its_document_is_a_regression_even_when_another_gained_one():
    before = snap(FOUND, MISSED)
    after = snap(query("found?", hit=False, rr=0.0, recall=0.0, abstention=True),
                 query("missed?", hit=True, rr=1.0, recall=1.0, abstention=True))
    assert before["aggregates"]["hit_at_k"] == after["aggregates"]["hit_at_k"]

    regressions, notes = baseline.compare(before, after)

    assert regressions == ["the relevant document is no longer among the top k: Golden :: found?"]
    assert notes == ["the relevant document is now among the top k: Golden :: missed?"]


def test_an_abstention_that_was_right_and_no_longer_is_is_a_regression():
    regressions, _ = baseline.compare(snap(ABSENT), snap(query("absent?", abstention=False)))
    assert regressions == ["the abstention decision is no longer right: Golden :: absent?"]


def test_an_abstention_that_was_wrong_and_is_now_right_is_a_note():
    regressions, notes = baseline.compare(snap(query("absent?", abstention=False)), snap(ABSENT))
    assert regressions == []
    assert notes == ["the abstention decision is now right: Golden :: absent?"]


def test_a_question_already_missed_in_the_baseline_is_not_a_regression():
    assert baseline.compare(snap(MISSED), snap(MISSED)) == ([], [])


def test_a_changed_question_set_is_a_regression_in_both_directions():
    regressions, _ = baseline.compare(snap(FOUND, SECOND), snap(FOUND, MISSED))
    assert regressions[:2] == ["not in this run: Golden :: second?", "not in the baseline: Golden :: missed?"]


def test_a_question_that_stopped_being_measured_is_a_regression():
    regressions, _ = baseline.compare(snap(FOUND), snap(query("found?", abstention=True)))
    assert regressions == ["measured differently than in the baseline (hit): Golden :: found?"]


def test_a_document_that_slips_one_place_is_a_note_and_further_is_a_regression():
    def at(rank):
        return snap(FOUND, query("ranked?", hit=True, rr=round(1 / rank, 3), recall=1.0, abstention=True),
                    *[query(f"filler {n}?", hit=True, rr=1.0, recall=1.0, abstention=True) for n in range(30)])

    assert baseline.compare(at(1), at(2)) == ([], ["the relevant document slipped from rank 1 to 2: Golden :: ranked?"])
    assert baseline.compare(at(1), at(3)) == (["the relevant document fell from rank 1 to 3: Golden :: ranked?"], [])
    assert baseline.compare(at(2), at(5)) == (["the relevant document fell from rank 2 to 5: Golden :: ranked?"], [])
    assert baseline.compare(at(3), at(1)) == ([], ["the relevant document rose from rank 3 to 1: Golden :: ranked?"])


def test_a_question_that_finds_fewer_of_its_documents_is_a_regression_though_it_still_hits():
    def with_recall(recall):
        return snap(query("both?", hit=True, rr=1.0, recall=recall, abstention=True),
                    *[query(f"filler {n}?", hit=True, rr=1.0, recall=1.0, abstention=True) for n in range(30)])

    regressions, _ = baseline.compare(with_recall(1.0), with_recall(0.5))
    assert regressions == ["fewer of the relevant documents are among the top k (1.0 to 0.5): Golden :: both?"]
    assert baseline.compare(with_recall(0.5), with_recall(0.5)) == ([], [])


def test_an_average_that_fell_beyond_its_tolerance_is_a_regression():
    def many(rank_two):
        return snap(*[query(f"q{n}?", hit=True, rr=0.5 if n < rank_two else 1.0, recall=1.0, abstention=True) for n in range(20)])

    # One-place slips are notes one by one; enough of them together are a regression.
    regressions, notes = baseline.compare(many(0), many(4))
    assert regressions == [f"mrr fell from 1.000 to 0.900 (tolerance {baseline.MRR_TOLERANCE})"]
    assert len(notes) == 4
    assert baseline.compare(many(0), many(1))[0] == []


def test_a_failed_request_is_a_regression_and_never_a_right_abstention():
    failed = {**query("absent?", abstention=True), "result": {"error": "timed out", "sources": []}}
    taken = baseline.snapshot(report(failed), "abc1234")
    assert baseline.errors(taken) == ["Golden :: absent?"]

    regressions, notes = baseline.compare(snap(query("absent?", abstention=False)), taken)

    assert regressions == ["the request failed: Golden :: absent?"]
    assert notes == []


def test_a_request_without_an_error_is_not_listed_as_failed():
    fine = {**FOUND, "result": {"error": None, "sources": [{}]}}
    assert baseline.errors(baseline.snapshot(report(fine), "abc1234")) == []


def test_optional_suites_are_not_part_of_the_snapshot():
    both = {"suites": [{"name": "Golden", "queries": [FOUND]}, {"name": "Min Score Strict", "queries": [ABSENT]}]}
    taken = baseline.snapshot(both, "abc1234", {"Min Score Strict"})
    assert set(taken["questions"]) == {"Golden :: found?"}
    assert baseline.compare(snap(FOUND), taken) == ([], [])


def test_a_question_asked_twice_in_one_suite_is_refused():
    with pytest.raises(ValueError, match="asked twice"):
        snap(FOUND, FOUND)


def test_the_same_question_in_two_suites_is_two_entries():
    two = {"suites": [{"name": "A", "queries": [FOUND]}, {"name": "B", "queries": [FOUND]}]}
    assert set(baseline.snapshot(two, "abc1234")["questions"]) == {"A :: found?", "B :: found?"}


def test_a_question_that_started_being_measured_is_a_regression_until_the_baseline_is_measured_again():
    regressions, _ = baseline.compare(snap(query("found?", abstention=True)), snap(FOUND))
    assert regressions == ["measured differently than in the baseline (hit): Golden :: found?"]


def test_an_average_that_rose_is_a_note():
    regressions, notes = baseline.compare(snap(SECOND), snap(query("second?", hit=True, rr=1.0, recall=1.0, abstention=True)))
    assert regressions == []
    assert notes == [
        "the relevant document rose from rank 2 to 1: Golden :: second?",
        "mrr rose from 0.500 to 1.000",
        "context_recall rose from 0.500 to 1.000",
    ]


def test_compare_does_not_change_its_arguments():
    before, after = snap(FOUND, SECOND), snap(FOUND, MISSED)
    kept = copy.deepcopy((before, after))
    baseline.compare(before, after)
    assert (before, after) == kept


# ── what counts as a relevant source ─────────────────────────────────────────

SOURCES = [
    {"filename": "technical_0001.txt", "domain": "technical", "content": "Dynamic padding pads to the longest in the batch."},
    {"filename": "technical_0013.txt", "domain": "technical", "content": "A collate function."},
    {"filename": "hr_policy_0040_0040.txt", "domain": "hr_policy", "content": "Overtime must be approved in advance."},
]


def test_a_document_is_relevant_by_its_filename_at_its_rank():
    result = metrics.retrieval_metrics(SOURCES, relevant_docs=["technical_0013"], k=5)
    assert result == {"hit_at_k": True, "mrr": 0.5, "context_recall": 1.0, "k": 5}


def test_the_domain_of_a_source_is_not_relevance():
    result = metrics.retrieval_metrics(
        [{"filename": "ADAMSGOLF.txt", "domain": "contracts", "content": ""}], relevant_docs=["contracts"], k=5
    )
    assert result["hit_at_k"] is False and result["mrr"] == 0.0


def test_a_passage_is_relevant_by_a_phrase_of_its_text_whatever_the_case():
    result = metrics.retrieval_metrics(SOURCES, relevant_docs=[], relevant_text=["overtime"], k=5)
    assert result == {"hit_at_k": True, "mrr": round(1 / 3, 3), "context_recall": 1.0, "k": 5}
    assert metrics.retrieval_metrics(SOURCES, relevant_docs=[], relevant_text=["gift"], k=5)["hit_at_k"] is False


def test_a_relevant_source_below_k_does_not_count():
    assert metrics.retrieval_metrics(SOURCES, relevant_docs=["hr_policy_0040"], k=2)["hit_at_k"] is False


def test_recall_is_the_share_of_the_named_documents_found():
    result = metrics.retrieval_metrics(SOURCES, relevant_docs=["technical_0013", "technical_0099"], k=5)
    assert result["context_recall"] == 0.5 and result["hit_at_k"] is True


def test_a_question_with_no_relevance_given_has_no_retrieval_metric():
    assert metrics.retrieval_metrics(SOURCES, relevant_docs=[], relevant_text=[], k=5)["hit_at_k"] is None
    assert metrics.retrieval_metrics(SOURCES, relevant_docs=[], k=5)["mrr"] is None


def test_a_source_without_text_or_filename_is_not_relevant_and_does_not_fail():
    result = metrics.retrieval_metrics([{"content": None}, {}], relevant_docs=["x"], relevant_text=["y"], k=5)
    assert result["hit_at_k"] is False


# --- evidence and parse checks (parsing_report.py adds them to the report) ---------------


def evidenced(question, hit=True, rank=1, at_budget=True, preserved=True):
    q = query(question, hit=True, rr=1.0, recall=1.0, abstention=True)
    q["quality_metrics"]["evidence"] = {"hit": hit, "rank": rank, "at_budget": at_budget, "preserved": preserved}
    return q


def parsed(*queries, checks=None, slices=None):
    r = report(*queries)
    r["hard_pages"] = {"t.pdf": {"checks": [{"check": c, "passed": p} for c, p in (checks or {}).items()]}}
    r["slices"] = slices or {}
    return baseline.snapshot(r, "abc1234")


def test_snapshot_records_evidence_per_question_and_each_parse_check():
    taken = parsed(evidenced("e?", rank=2, at_budget=False), checks={'"KX" present': True})
    assert taken["questions"]["Golden :: e?"] == {
        "hit": True, "reciprocal_rank": 1.0, "recall": 1.0, "abstention_correct": True,
        "evidence_hit": True, "evidence_rank": 2, "evidence_at_budget": False, "evidence_preserved": True,
    }
    assert taken["checks"] == {'t.pdf :: "KX" present': True}


def test_a_report_without_parsing_has_no_checks_or_slices_in_its_snapshot():
    assert set(snap(FOUND)) == {"commit", "k", "aggregates", "questions"}


def test_evidence_lost_in_ingestion_and_evidence_out_of_the_top_k_are_regressions():
    regressions, _ = baseline.compare(parsed(evidenced("e?")), parsed(evidenced("e?", hit=False, rank=None, preserved=False)))
    assert regressions == [
        "the evidence is no longer in the index (lost in ingestion): Golden :: e?",
        "the evidence is no longer among the top k: Golden :: e?",
    ]


def test_evidence_that_slips_one_place_is_a_note_and_further_is_a_regression():
    _, notes = baseline.compare(parsed(evidenced("e?", rank=1)), parsed(evidenced("e?", rank=2)))
    assert notes == ["the evidence slipped from rank 1 to 2: Golden :: e?"]
    regressions, _ = baseline.compare(parsed(evidenced("e?", rank=1)), parsed(evidenced("e?", rank=3)))
    assert regressions == ["the evidence fell from rank 1 to 3: Golden :: e?"]


def test_evidence_that_leaves_the_word_budget_is_a_note():
    regressions, notes = baseline.compare(parsed(evidenced("e?")), parsed(evidenced("e?", at_budget=False)))
    assert regressions == []
    assert notes == ["the evidence no longer fits the word budget: Golden :: e?"]


def test_evidence_the_baseline_does_not_record_is_not_compared():
    assert baseline.compare(snap(query("e?", hit=True, rr=1.0, recall=1.0, abstention=True)),
                            snap(evidenced("e?", hit=False, rank=None, preserved=False))) == ([], [])


def test_evidence_the_baseline_records_and_the_run_could_not_measure_is_a_regression():
    regressions, _ = baseline.compare(parsed(evidenced("e?")), snap(query("e?", hit=True, rr=1.0, recall=1.0, abstention=True)))
    assert regressions == ["measured differently than in the baseline (evidence): Golden :: e?"]


def test_a_parse_check_that_fails_is_a_regression_and_one_that_passes_is_a_note():
    before = parsed(checks={"a": True, "b": False})
    regressions, notes = baseline.compare(before, parsed(checks={"a": False, "b": True}))
    assert regressions == ["parse check fails: t.pdf :: a"]
    assert notes == ["parse check now passes: t.pdf :: b"]


def test_a_changed_set_of_parse_checks_is_a_regression_in_both_directions():
    regressions, _ = baseline.compare(parsed(checks={"a": True}), parsed(checks={"b": True}))
    assert regressions == ["parse check not in this run: t.pdf :: a", "parse check not in the baseline: t.pdf :: b"]


def test_a_slice_that_leaves_its_baseline_interval_is_a_note_not_a_regression():
    def at(mean, low, high):
        return {"questions": {"all": {"evidence_hit": {"mean": mean, "low": low, "high": high, "n": 40}}}}

    regressions, notes = baseline.compare(parsed(slices=at(0.8, 0.7, 0.9)), parsed(slices=at(0.6, 0.5, 0.7)))
    assert regressions == []
    assert notes == ["questions slice all: evidence_hit fell below the baseline interval (0.60 < 0.70)"]
    assert baseline.compare(parsed(slices=at(0.8, 0.7, 0.9)), parsed(slices=at(0.75, 0.6, 0.85))) == ([], [])
