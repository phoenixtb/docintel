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
            failed = bool((query.get("result") or {}).get("error"))
            if failed:
                entry["error"] = True
            if failed or any(value is not None for value in entry.values()):
                key = question_key(suite["name"], query["question"])
                if key in questions:
                    raise ValueError(f"asked twice in one suite, so its result cannot be told apart: {key}")
                questions[key] = entry
    return {"commit": commit, "k": 5, "aggregates": aggregates(questions), "questions": questions}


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
    its tolerance.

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

    for field, tolerance in (("mrr", MRR_TOLERANCE), ("context_recall", RECALL_TOLERANCE)):
        was, now = baseline["aggregates"].get(field), current["aggregates"].get(field)
        if was is None or now is None:
            continue
        if now < was - tolerance:
            regressions.append(f"{field} fell from {was:.3f} to {now:.3f} (tolerance {tolerance})")
        elif now > was + tolerance:
            notes.append(f"{field} rose from {was:.3f} to {now:.3f}")

    return regressions, notes
