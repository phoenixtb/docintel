"""
The retrieval baseline: what the pipeline retrieved for each question of the golden
set the last time somebody looked and accepted it, and the comparison of a new run
against it.

A threshold on an average (hit@k >= 0.9) says nothing about which question was lost,
and lets one question be lost for every one gained. The baseline is per question: a
question that was answered from the right document and no longer is, is a regression
whatever the average does.

Retrieval-only runs: embedding and reranking with no generation, so a run repeats
closely enough to compare question by question (three runs of the same code gave the
same result for every question). Follow-up questions are the exception: what is searched
for depends on a generated first answer, a rewriting by the model and its timeout, so run a
lost follow-up again on an idle machine before believing it. The one allowance is rank: two passages the reranker
scores alike can swap, so a document that slips one place is a note, and one that
slips further is a regression.

Suites that run only when an environment variable asks for them are not part of the
baseline: it describes the set every run asks.

Parsing (parsing_report.py) adds, where a question has evidence: whether the evidence was
among the top k, its rank, whether it fit the word budget and whether ingestion kept it at all;
and a pass or fail per parse check of the hard-page documents. A kept fact that is lost, a parse
check that fails, evidence that leaves the top k or falls more than one place is a regression;
evidence that leaves the budget is a note. These rules apply once the baseline records the
fields: a baseline measured before them compares as it did. Slice means move only as the
questions under them do, so a slice that leaves its recorded 95% interval is a note, for
reading a parser trial, not a second verdict on the same questions.

Pure functions over the report run_tests.py builds; no network, no clock.
"""

from __future__ import annotations

MRR_TOLERANCE = 0.03
RECALL_TOLERANCE = 0.03


def question_key(suite: str, question: str) -> str:
    return f"{suite} :: {question}"


def snapshot(report: dict, commit: str, optional_suites: frozenset[str] | set[str] = frozenset()) -> dict:
    """What a retrieval-only report says, reduced to what is compared."""
    questions: dict[str, dict] = {}
    for suite in report.get("suites", []):
        if suite["name"] in optional_suites:
            continue
        for query in suite["queries"]:
            quality = query.get("quality_metrics") or {}
            retrieval = quality.get("retrieval") or {}
            generation = quality.get("generation") or {}
            entry = {
                "hit": retrieval.get("hit_at_k"),
                "reciprocal_rank": retrieval.get("mrr"),
                "recall": retrieval.get("context_recall"),
                "abstention_correct": generation.get("abstention_correct"),
            }
            found = quality.get("evidence")
            if found is not None:
                entry |= {
                    "evidence_hit": found["hit"],
                    "evidence_rank": found["rank"],
                    "evidence_at_budget": found["at_budget"],
                    "evidence_preserved": found["preserved"],
                }
            failed = bool((query.get("result") or {}).get("error"))
            if failed:
                entry["error"] = True
            if failed or any(value is not None for value in entry.values()):
                key = question_key(suite["name"], query["question"])
                if key in questions:
                    raise ValueError(f"asked twice in one suite, so its result cannot be told apart: {key}")
                questions[key] = entry
    taken = {"commit": commit, "k": 5, "aggregates": aggregates(questions), "questions": questions}
    if "hard_pages" in report:
        taken["checks"] = {
            check_key(filename, result["check"]): result["passed"]
            for filename, page in report["hard_pages"].items()
            for result in page["checks"]
        }
        taken["slices"] = {
            group: {
                name: {field: {"mean": s["mean"], "low": s["low"], "high": s["high"], "n": s["n"]}
                       for field, s in summary.items() if s}
                for name, summary in slices.items()
            }
            for group, slices in report.get("slices", {}).items()
        }
    return taken


def check_key(filename: str, check: str) -> str:
    return f"{filename} :: {check}"


def errors(taken: dict) -> list[str]:
    """The questions of a snapshot whose request failed: nothing was measured for them."""
    return sorted(key for key, entry in taken["questions"].items() if entry.get("error"))


def aggregates(questions: dict[str, dict]) -> dict:
    def mean(field: str) -> float | None:
        values = [float(q[field]) for q in questions.values() if q.get(field) is not None]
        return round(sum(values) / len(values), 3) if values else None

    return {
        "hit_at_k": mean("hit"),
        "mrr": mean("reciprocal_rank"),
        "context_recall": mean("recall"),
        "abstention_correct": mean("abstention_correct"),
        "questions": len(questions),
    }


def _rank(reciprocal_rank: float | None) -> int | None:
    return round(1 / reciprocal_rank) if reciprocal_rank else None


def compare(baseline: dict, current: dict) -> tuple[list[str], list[str]]:
    """
    Regressions (the run fails) and notes (it does not) of a run against the baseline.

    Regressions: a question whose request failed (an empty result would otherwise read
    as an abstention); a question the baseline has and the run does not, or the
    reverse (the baseline no longer describes the set: measure it again); a question
    whose document was among the top k and no longer is, or slipped more than one
    place, or of whose documents fewer are found; an abstention decision that was right
    and no longer is; an average of reciprocal rank or recall that fell by more than
    its tolerance; the evidence and parse-check losses the module docstring lists.

    Notes: a document that slipped one place; questions that got better and averages
    that rose, which are reasons to update the baseline so that the gain is held.
    """
    regressions: list[str] = []
    notes: list[str] = []
    before, after = baseline["questions"], current["questions"]

    for key in errors(current):
        regressions.append(f"the request failed: {key}")
    for key in sorted(set(before) - set(after)):
        regressions.append(f"not in this run: {key}")
    for key in sorted(set(after) - set(before)):
        regressions.append(f"not in the baseline: {key}")

    for key in sorted(set(before) & set(after)):
        if after[key].get("error"):
            continue
        for field, lost, gained in (
            ("hit", "the relevant document is no longer among the top k", "the relevant document is now among the top k"),
            ("abstention_correct", "the abstention decision is no longer right", "the abstention decision is now right"),
        ):
            was, now = before[key].get(field), after[key].get(field)
            if was and now is not None and not now:
                regressions.append(f"{lost}: {key}")
            elif was is not None and not was and now:
                notes.append(f"{gained}: {key}")
            elif (was is None) != (now is None):
                regressions.append(f"measured differently than in the baseline ({field}): {key}")

        was_rank, now_rank = _rank(before[key].get("reciprocal_rank")), _rank(after[key].get("reciprocal_rank"))
        if was_rank and now_rank:
            if now_rank > was_rank + 1:
                regressions.append(f"the relevant document fell from rank {was_rank} to {now_rank}: {key}")
            elif now_rank == was_rank + 1:
                notes.append(f"the relevant document slipped from rank {was_rank} to {now_rank}: {key}")
            elif now_rank < was_rank:
                notes.append(f"the relevant document rose from rank {was_rank} to {now_rank}: {key}")

        was_recall, now_recall = before[key].get("recall"), after[key].get("recall")
        if after[key].get("hit") and was_recall is not None and now_recall is not None and now_recall < was_recall:
            regressions.append(f"fewer of the relevant documents are among the top k ({was_recall} to {now_recall}): {key}")

        _compare_evidence(key, before[key], after[key], regressions, notes)

    _compare_checks(baseline, current, regressions, notes)
    _compare_slices(baseline, current, notes)

    for field, tolerance in (("mrr", MRR_TOLERANCE), ("context_recall", RECALL_TOLERANCE)):
        was, now = baseline["aggregates"].get(field), current["aggregates"].get(field)
        if was is None or now is None:
            continue
        if now < was - tolerance:
            regressions.append(f"{field} fell from {was:.3f} to {now:.3f} (tolerance {tolerance})")
        elif now > was + tolerance:
            notes.append(f"{field} rose from {was:.3f} to {now:.3f}")

    return regressions, notes


def _compare_evidence(key: str, was: dict, now: dict, regressions: list[str], notes: list[str]) -> None:
    if "evidence_hit" not in was:
        return
    if "evidence_hit" not in now:
        regressions.append(f"measured differently than in the baseline (evidence): {key}")
        return
    if was["evidence_preserved"] and not now["evidence_preserved"]:
        regressions.append(f"the evidence is no longer in the index (lost in ingestion): {key}")
    elif not was["evidence_preserved"] and now["evidence_preserved"]:
        notes.append(f"the evidence is now in the index: {key}")
    if was["evidence_hit"] and not now["evidence_hit"]:
        regressions.append(f"the evidence is no longer among the top k: {key}")
    elif not was["evidence_hit"] and now["evidence_hit"]:
        notes.append(f"the evidence is now among the top k: {key}")
    was_rank, now_rank = was.get("evidence_rank"), now.get("evidence_rank")
    if was_rank and now_rank:
        if now_rank > was_rank + 1:
            regressions.append(f"the evidence fell from rank {was_rank} to {now_rank}: {key}")
        elif now_rank == was_rank + 1:
            notes.append(f"the evidence slipped from rank {was_rank} to {now_rank}: {key}")
        elif now_rank < was_rank:
            notes.append(f"the evidence rose from rank {was_rank} to {now_rank}: {key}")
    if was["evidence_at_budget"] and not now["evidence_at_budget"]:
        notes.append(f"the evidence no longer fits the word budget: {key}")
    elif not was["evidence_at_budget"] and now["evidence_at_budget"]:
        notes.append(f"the evidence now fits the word budget: {key}")


def _compare_checks(baseline: dict, current: dict, regressions: list[str], notes: list[str]) -> None:
    if "checks" not in baseline:
        return
    before, after = baseline["checks"], current.get("checks", {})
    for key in sorted(set(before) - set(after)):
        regressions.append(f"parse check not in this run: {key}")
    for key in sorted(set(after) - set(before)):
        regressions.append(f"parse check not in the baseline: {key}")
    for key in sorted(set(before) & set(after)):
        if before[key] and not after[key]:
            regressions.append(f"parse check fails: {key}")
        elif not before[key] and after[key]:
            notes.append(f"parse check now passes: {key}")


def _compare_slices(baseline: dict, current: dict, notes: list[str]) -> None:
    for group, slices in baseline.get("slices", {}).items():
        for name, fields in slices.items():
            for field, was in fields.items():
                now = current.get("slices", {}).get(group, {}).get(name, {}).get(field)
                if now is None:
                    continue
                if now["mean"] < was["low"]:
                    notes.append(f"{group} slice {name}: {field} fell below the baseline interval "
                                 f"({now['mean']:.2f} < {was['low']:.2f})")
                elif now["mean"] > was["high"]:
                    notes.append(f"{group} slice {name}: {field} rose above the baseline interval "
                                 f"({now['mean']:.2f} > {was['high']:.2f})")
