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


@pytest.mark.parametrize(
    "rr,regressed,noted",
    [(1.0, False, False), (0.98, False, False), (0.9, True, False)],
)
def test_reciprocal_rank_is_compared_as_an_average_with_a_tolerance(rr, regressed, noted):
    before = snap(FOUND)
    after = snap(query("found?", hit=True, rr=rr, recall=1.0, abstention=True))
    regressions, notes = baseline.compare(before, after)
    assert bool(regressions) is regressed and bool(notes) is noted
    if regressed:
        assert regressions == [f"mrr fell from 1.000 to {rr:.3f} (tolerance {baseline.MRR_TOLERANCE})"]


def test_an_average_that_rose_is_a_note():
    regressions, notes = baseline.compare(snap(SECOND), snap(query("second?", hit=True, rr=1.0, recall=1.0, abstention=True)))
    assert regressions == []
    assert notes == ["mrr rose from 0.500 to 1.000", "context_recall rose from 0.500 to 1.000"]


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
