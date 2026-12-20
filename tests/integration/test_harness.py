"""
Unit tests for the integration harness's own logic (run_tests.py / metrics.py).

No live services required — pure function tests against synthetic inputs.
This is what CI (.github/workflows/integration-tests.yml) actually gates:
GitHub-hosted runners have no LMForge, so real embed/rerank/generation
against the seeded corpus cannot run there (see G3 notes in that workflow
and tasks/05-2026-gaps-plan.md). These tests protect the harness's gating
and abstention-scoring logic from silent regressions; the real
retrieval-quality gate (--retrieval-only --gate) is a local/nightly command
against a machine with LMForge running.
"""

from __future__ import annotations

import sys
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).parent))

import metrics  # noqa: E402
from run_tests import check_gate, evaluate, token_scopes  # noqa: E402


def _result(answer: str = "", source_count: int = 0, error: str | None = None) -> dict:
    return {
        "answer": answer,
        "thinking_length": 0,
        "sources": [{"content": ""}] * source_count,
        "source_count": source_count,
        "latency_seconds": 1.0,
        "error": error,
        "cache_hit": False,
        "reranker_degraded": False,
    }


# ---------------------------------------------------------------------------
# evaluate() — abstention correctness (G1 fix)
# ---------------------------------------------------------------------------

def test_correct_abstention_passes_with_zero_sources():
    """A near-miss query that correctly abstains (0 sources, canned response)
    must PASS — this was the pre-G1 bug (sources_ok required source_count > 0
    even for expect_abstention=True, so every correct abstention 'failed')."""
    result = _result(answer="I couldn't find relevant information in the uploaded documents.", source_count=0)
    ev = evaluate(result, expect_keywords=["relevant"], expect_abstention=True)
    assert ev["passed"] is True
    assert ev["abstention_correct"] is True


def test_incorrect_abstention_fails_even_with_keyword_hit():
    """The model wrongly abstains on an answerable query — must fail overall
    even if expect_keywords happens to match (e.g. via echoed question text)."""
    result = _result(answer="I couldn't find relevant information in the uploaded documents.", source_count=0)
    ev = evaluate(result, expect_keywords=["policy"], expect_abstention=False)
    assert ev["abstention_correct"] is False
    assert ev["passed"] is False


# ---------------------------------------------------------------------------
# has_gap_remark()
# ---------------------------------------------------------------------------

@pytest.mark.parametrize("remark", [
    "The documents do not specify how long the investigation takes.",
    "The retrieved context doesn't explicitly mention a deadline.",
    "The exact fee is not explicitly stated in the provided documents.",
    "I don't have information regarding the renewal terms in the available documents.",
    "There is no information about appeals in the documents.",
])
def test_an_answer_that_adds_what_the_documents_lack_has_a_gap_remark(remark):
    assert metrics.has_gap_remark(f"Report it to HR [1]. {remark}")


@pytest.mark.parametrize("statement", [
    "The distributor does not sell outside the market [2].",
    "Based on the retrieved documents, the Sponsor does not pay any expenses directly [1].",
    "Documents that do not carry a signature are returned [1].",
    "Any service not specified in the Order Form is billed separately [3].",
])
def test_a_rule_stated_in_the_negative_is_no_gap_remark(statement):
    assert metrics.has_gap_remark(f"Report it to HR [1]. {statement}") is False


def test_an_abstention_has_no_gap_remark():
    assert metrics.has_gap_remark("The documents do not contain anything about Slurm.") is None


# ---------------------------------------------------------------------------
# citation_coverage() — G6
# ---------------------------------------------------------------------------

def test_citation_coverage_full():
    answer = "Employees get 25 days of annual leave [1]. Carry-over is capped at 5 days [2]."
    assert metrics.citation_coverage(answer, num_sources=2) == 1.0


def test_citation_coverage_partial():
    answer = (
        "The notice period is one month [1]. "
        "Managers may extend it in writing. "
        "Extensions are capped at three months [2]. "
        "This applies to all permanent staff."
    )
    assert metrics.citation_coverage(answer, num_sources=2) == 0.5


def test_citation_coverage_out_of_range_marker_not_counted():
    """[7] with 3 sources is a hallucinated reference, not a citation."""
    answer = "The policy allows remote work [7]. Approval is required first [1]."
    assert metrics.citation_coverage(answer, num_sources=3) == 0.5


def test_citation_coverage_none_on_abstention():
    """Abstentions must not be scored — a correct abstention carries no markers
    and would otherwise drag the average to zero."""
    answer = "I don't have that information in the available documents."
    assert metrics.citation_coverage(answer, num_sources=3) is None


def test_citation_coverage_none_without_sources():
    assert metrics.citation_coverage("Some answer text here.", num_sources=0) is None
    assert metrics.citation_coverage("", num_sources=3) is None


def test_citation_coverage_ignores_short_fragments():
    """Headings / bullets shorter than 3 words don't enter the denominator."""
    answer = "Summary:\nEmployees receive stock options after one year [1]."
    assert metrics.citation_coverage(answer, num_sources=1) == 1.0


def test_citation_coverage_newline_separated_bullets():
    answer = (
        "Key points from the policy:\n"
        "- Annual leave is 25 days [1]\n"
        "- Sick leave requires a certificate [2]\n"
        "- Unpaid leave needs director approval"
    )
    # 4 segments >=3 words: intro (no marker), two cited bullets, one uncited.
    assert metrics.citation_coverage(answer, num_sources=2) == 0.5


def test_answerable_query_without_sources_fails():
    result = _result(answer="Here is a real answer with content.", source_count=0)
    ev = evaluate(result, expect_keywords=[], expect_abstention=False)
    assert ev["passed"] is False  # sources_ok requires source_count > 0


def test_answerable_query_with_sources_and_keywords_passes():
    result = _result(answer="The work-life balance policy encourages balance.", source_count=2)
    ev = evaluate(result, expect_keywords=["work-life", "balance"], expect_abstention=False)
    assert ev["passed"] is True


# ---------------------------------------------------------------------------
# is_abstention() — partial answers vs abstentions
# ---------------------------------------------------------------------------

def test_partial_answer_with_a_closing_not_covered_note_is_not_an_abstention():
    """The prompt asks for content first, then what the documents do not cover."""
    answer = (
        "The fund pays the Blockchain Administrator 0.20% of average net assets [1]. "
        "The documents do not cover payment in cryptocurrency."
    )
    assert metrics.is_abstention(answer) is False


def test_answer_with_a_not_covered_section_is_not_an_abstention():
    answer = (
        "Liability is capped at fees paid in the prior year [1].\n"
        "**Information Not Covered:** caps for indirect damages."
    )
    assert metrics.is_abstention(answer) is False


def test_opening_statement_of_absence_is_an_abstention():
    """A near-miss answer that leads with what is missing, then says what the
    documents do discuss, is a correct abstention."""
    answer = (
        "The retrieved documents do not contain information on deploying a model with "
        "TensorRT-LLM; they only discuss the Optimum library on AMD GPUs [1]."
    )
    assert metrics.is_abstention(answer) is True


def test_canned_refusal_is_an_abstention():
    assert metrics.is_abstention("I don't have that information in the available documents.") is True


# ---------------------------------------------------------------------------
# evaluate() — retrieval_only mode (G3)
# ---------------------------------------------------------------------------

def test_retrieval_only_abstention_from_source_count():
    """No answer text is generated in retrieval-only mode — abstention must be
    judged from source_count, not from text heuristics."""
    result = _result(answer="", source_count=0)
    ev = evaluate(result, expect_keywords=["policy"], expect_abstention=True, retrieval_only=True)
    assert ev["abstention_correct"] is True
    assert ev["passed"] is True


def test_retrieval_only_wrong_abstention_from_source_count():
    result = _result(answer="", source_count=3)
    ev = evaluate(result, expect_keywords=[], expect_abstention=True, retrieval_only=True)
    assert ev["abstention_correct"] is False
    assert ev["passed"] is False


def test_retrieval_only_answerable_with_sources_passes():
    result = _result(answer="", source_count=3)
    ev = evaluate(result, expect_keywords=["ignored"], expect_abstention=False, retrieval_only=True)
    assert ev["passed"] is True  # keyword/answer-length checks are skipped


# ---------------------------------------------------------------------------
# check_gate() — G3 CI gate thresholds
# ---------------------------------------------------------------------------

def _report(quality_summary: dict, suites: list | None = None) -> dict:
    return {"suites": suites or [], "quality_summary": quality_summary}


def test_gate_passes_when_all_thresholds_met():
    report = _report({
        "hit_at_k_avg": "0.95",
        "abstention_correct_rate": "9/10",
        "faithfulness_avg": "0.85",
    })
    gate_cfg = {"hit_at_k_min": 0.9, "abstention_correct_min": 0.9, "faithfulness_min": 0.8}
    assert check_gate(report, gate_cfg) == []


def test_gate_breaches_hit_at_k():
    report = _report({"hit_at_k_avg": "0.5", "abstention_correct_rate": "10/10"})
    breaches = check_gate(report, {"hit_at_k_min": 0.9})
    assert len(breaches) == 1
    assert "hit_at_k_avg" in breaches[0]


def test_gate_breaches_abstention_rate():
    report = _report({"hit_at_k_avg": "1.0", "abstention_correct_rate": "5/10"})
    breaches = check_gate(report, {"abstention_correct_min": 0.9})
    assert len(breaches) == 1
    assert "abstention_correct_rate" in breaches[0]


def test_gate_skips_faithfulness_when_judge_did_not_run():
    """CI runs --retrieval-only (no judge) — faithfulness_avg is None, and the
    faithfulness criterion must be silently skipped, not counted as a breach."""
    report = _report({"hit_at_k_avg": "1.0", "abstention_correct_rate": "10/10", "faithfulness_avg": None})
    breaches = check_gate(report, {"hit_at_k_min": 0.9, "abstention_correct_min": 0.9, "faithfulness_min": 0.8})
    assert breaches == []


def test_gate_breaches_reranker_degraded():
    report = _report(
        {"hit_at_k_avg": "1.0", "abstention_correct_rate": "10/10"},
        suites=[{"queries": [{"question": "q1", "eval": {"reranker_degraded": True}}]}],
    )
    breaches = check_gate(report, {"allow_reranker_degraded": False})
    assert len(breaches) == 1
    assert "reranker_degraded" in breaches[0]


def test_gate_missing_metrics_is_a_breach_not_a_silent_pass():
    """Running --gate without --metrics/--retrieval-only must fail loudly
    (no quality_summary at all), not silently report a passing gate."""
    report = {"suites": []}
    breaches = check_gate(report, {"hit_at_k_min": 0.9, "abstention_correct_min": 0.9})
    assert len(breaches) == 2


def test_gate_retrieval_only_uses_lower_abstention_floor():
    """--retrieval-only judges abstention from source_count alone, which can't
    tell a hard (embedding-adjacent) near-miss from a real miss — so it uses
    abstention_correct_min_retrieval_only instead of the full-mode bar."""
    report = _report({"abstention_correct_rate": "11/14"})  # 0.786
    gate_cfg = {"abstention_correct_min": 0.9, "abstention_correct_min_retrieval_only": 0.75}
    assert check_gate(report, gate_cfg, retrieval_only=True) == []
    assert check_gate(report, gate_cfg, retrieval_only=False) != []


def test_gate_retrieval_only_falls_back_to_full_bar_if_unconfigured():
    report = _report({"abstention_correct_rate": "8/10"})  # 0.8
    gate_cfg = {"abstention_correct_min": 0.9}  # no retrieval-only override configured
    breaches = check_gate(report, gate_cfg, retrieval_only=True)
    assert len(breaches) == 1


# ---------------------------------------------------------------------------
# metrics.py — retrieval_metrics / abstention_correct (unchanged by G4)
# ---------------------------------------------------------------------------

def test_retrieval_metrics_hit_and_mrr():
    sources = [
        {"filename": "technical_0001.txt", "domain": "technical"},
        {"filename": "hr_policy_0002.txt", "domain": "hr_policy"},
    ]
    result = metrics.retrieval_metrics(sources, relevant_docs=["hr_policy"], k=5)
    assert result["hit_at_k"] is True
    assert result["mrr"] == 0.5  # rank 2


def test_retrieval_metrics_no_relevant_docs_returns_none():
    result = metrics.retrieval_metrics([{"filename": "x"}], relevant_docs=[], k=5)
    assert result["hit_at_k"] is None


def test_abstention_correct_heuristic():
    assert metrics.abstention_correct("I couldn't find relevant information.", True) is True
    assert metrics.abstention_correct("The policy allows 20 days of leave.", False) is True
    assert metrics.abstention_correct("I couldn't find relevant information.", False) is False


# ---------------------------------------------------------------------------
# token_scopes() — the gateway requires the project id in the token's `aud`
# ---------------------------------------------------------------------------


def test_service_account_token_request_asks_for_the_project_audience():
    scopes = token_scopes("openid email profile", "123456789")
    assert scopes.split() == [
        "openid",
        "email",
        "profile",
        "urn:zitadel:iam:org:project:id:123456789:aud",
    ]


def test_project_audience_scope_is_not_requested_twice():
    configured = "openid urn:zitadel:iam:org:project:id:123456789:aud"
    assert token_scopes(configured, "123456789") == configured


def test_a_source_of_another_type_than_the_question_named_fails_it():
    result = {"answer": "", "sources": [{"domain": "contracts"}, {"domain": "technical"}], "source_count": 2, "error": None}

    def passed(document_type: str) -> bool:
        return evaluate(result, [], retrieval_only=True, document_type=document_type)["passed"]

    assert passed("all")
    assert not passed("contracts")
