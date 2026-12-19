"""
LmforgeReranker against the LMForge rerank contract (docs/contracts/reranker.md):
probability scores pass through; every failure mode degrades with a reason and
keeps retrieval order — never misread or dropped documents.
"""

from types import SimpleNamespace

import httpx
import pytest
from haystack import Document

from src.components import reranker as reranker_module
from src.components.reranker import LmforgeReranker

DOCS = [
    Document(id="a", content="Employees accrue annual leave", score=0.031),
    Document(id="b", content="The fund shall pay the blockchain administrator a fee", score=0.030),
    Document(id="c", content="Franchise royalty of 5% of gross sales", score=0.029),
]


def _respond(monkeypatch, status=200, json=None, exc=None):
    """Every call of the reranker's client gets this answer; retries do not wait."""
    calls = []

    def fake_post(self, url, json=None, **_):  # noqa: A002 - mirrors httpx.Client.post
        calls.append({"url": url, "json": json})
        if exc is not None:
            raise exc
        return httpx.Response(status, json=json_body, request=httpx.Request("POST", url))

    json_body = json
    monkeypatch.setattr(httpx.Client, "post", fake_post)
    monkeypatch.setattr(reranker_module, "time", SimpleNamespace(sleep=lambda _s: None))
    return calls


def test_probability_scores_are_used_as_is_and_sorted(monkeypatch):
    calls = _respond(
        monkeypatch,
        json={
            "score_type": "probability",
            "results": [
                {"index": 0, "relevance_score": 0.00001},
                {"index": 1, "relevance_score": 0.22},
            ],
        },
    )

    out = LmforgeReranker(url="http://lmforge/v1", top_k=2).run(query="q", documents=DOCS)

    assert out["reranker_degraded"] is False and out["degraded_reason"] is None
    assert [(d.id, d.score) for d in out["documents"]] == [("b", 0.22), ("a", 0.00001)]
    assert calls[0]["url"] == "http://lmforge/v1/rerank"
    assert calls[0]["json"]["top_n"] == 2


@pytest.mark.parametrize("score_type", [None, "logit", "sigmoid"])
def test_undeclared_or_other_score_scale_degrades_instead_of_being_misread(monkeypatch, score_type):
    body = {"results": [{"index": 1, "relevance_score": 0.66}]}
    if score_type:
        body["score_type"] = score_type
    _respond(monkeypatch, json=body)

    out = LmforgeReranker(top_k=2).run(query="q", documents=DOCS)

    assert out["reranker_degraded"] is True
    assert out["degraded_reason"] == "unsupported_score_contract"
    assert [d.id for d in out["documents"]] == ["a", "b"]  # retrieval order, capped to top_k


@pytest.mark.parametrize(
    "status, code",
    [(400, "query_too_long"), (400, "input_too_long"), (422, "reranker_unusable")],
)
def test_lmforge_error_codes_degrade_with_that_code(monkeypatch, status, code):
    _respond(
        monkeypatch,
        status=status,
        json={
            "error": {"message": "x", "type": "invalid_request_error", "param": None, "code": code}
        },
    )

    out = LmforgeReranker().run(query="q", documents=DOCS)

    assert out["reranker_degraded"] is True
    assert out["degraded_reason"] == code
    assert [d.score for d in out["documents"]] == [0.031, 0.030, 0.029]  # fused scores kept


def test_unknown_error_reports_the_http_status(monkeypatch):
    _respond(monkeypatch, status=500, json={"error": {"message": "boom", "code": None}})

    assert LmforgeReranker().run(query="q", documents=DOCS)["degraded_reason"] == "http_500"


def test_transport_failure_degrades_as_unavailable(monkeypatch):
    _respond(monkeypatch, exc=httpx.ConnectTimeout("timed out"))

    out = LmforgeReranker().run(query="q", documents=DOCS)

    assert out["reranker_degraded"] is True
    assert out["degraded_reason"] == "unavailable"
    assert len(out["documents"]) == 3


def test_truncated_documents_are_logged_and_still_scored(monkeypatch, caplog):
    _respond(
        monkeypatch,
        json={
            "score_type": "probability",
            "meta": {"truncated_documents": [2]},
            "results": [{"index": 2, "relevance_score": 0.4}],
        },
    )

    with caplog.at_level("INFO"):
        out = LmforgeReranker().run(query="q", documents=DOCS)

    assert out["reranker_degraded"] is False
    assert out["documents"][0].id == "c"
    assert "truncated 1 long document" in caplog.text


def test_no_documents_makes_no_call(monkeypatch):
    calls = _respond(monkeypatch, json={})

    out = LmforgeReranker().run(query="q", documents=[])

    assert out == {"documents": [], "reranker_degraded": False, "degraded_reason": None}
    assert calls == []


# ---------------------------------------------------------------------------
# Timeouts, retry, circuit breaker
# ---------------------------------------------------------------------------

OK_BODY = {"score_type": "probability", "results": [{"index": 0, "relevance_score": 0.9}]}


class Clock:
    def __init__(self):
        self.now = 1000.0

    def __call__(self):
        return self.now


def _scripted(monkeypatch, answers):
    """Each call takes the next answer: an exception to raise, or (status, json)."""
    calls = []
    script = list(answers)

    def fake_post(self, url, json=None, **_):  # noqa: A002
        calls.append(json)
        answer = script.pop(0)
        if isinstance(answer, Exception):
            raise answer
        status, body = answer
        return httpx.Response(status, json=body, request=httpx.Request("POST", url))

    monkeypatch.setattr(httpx.Client, "post", fake_post)
    return calls


def _reranker(**kwargs):
    slept = []
    kwargs.setdefault("sleep", slept.append)
    kwargs.setdefault("jitter", lambda: 0.5)
    r = LmforgeReranker(**kwargs)
    return r, slept


@pytest.mark.parametrize(
    "first",
    [httpx.ConnectError("refused"), (503, {"error": {}}), (429, {"error": {}}), (500, None)],
)
def test_a_failure_a_second_attempt_can_fix_is_retried_once_after_a_jittered_wait(
    monkeypatch, first
):
    calls = _scripted(monkeypatch, [first, (200, OK_BODY)])
    r, slept = _reranker(retry_backoff_s=0.2)

    out = r.run(query="q", documents=DOCS)

    assert out["reranker_degraded"] is False
    assert len(calls) == 2
    assert slept == [0.1]  # 0.2 s * 2**0 * jitter 0.5


def test_retries_stop_at_the_limit_and_the_wait_doubles(monkeypatch):
    calls = _scripted(monkeypatch, [httpx.ConnectError("refused")] * 3)
    r, slept = _reranker(max_retries=2, retry_backoff_s=0.2)

    out = r.run(query="q", documents=DOCS)

    assert out["degraded_reason"] == "unavailable"
    assert len(calls) == 3
    assert slept == [0.1, 0.2]


def test_a_read_timeout_is_not_retried(monkeypatch):
    calls = _scripted(monkeypatch, [httpx.ReadTimeout("slow")])
    r, slept = _reranker()

    out = r.run(query="q", documents=DOCS)

    assert out["degraded_reason"] == "unavailable"
    assert len(calls) == 1 and slept == []


@pytest.mark.parametrize("status, code", [(400, "query_too_long"), (422, "reranker_unusable")])
def test_a_refusal_of_the_request_is_not_retried(monkeypatch, status, code):
    calls = _scripted(monkeypatch, [(status, {"error": {"code": code}})])
    r, slept = _reranker()

    assert r.run(query="q", documents=DOCS)["degraded_reason"] == code
    assert len(calls) == 1 and slept == []


def test_the_breaker_opens_after_consecutive_failed_calls_and_skips_lmforge(monkeypatch):
    calls = _scripted(monkeypatch, [httpx.ReadTimeout("slow")] * 3)
    clock = Clock()
    r, _ = _reranker(breaker_failures=3, breaker_open_s=30.0, monotonic=clock)

    reasons = [r.run(query="q", documents=DOCS)["degraded_reason"] for _ in range(5)]

    assert reasons == ["unavailable"] * 3 + ["circuit_open"] * 2
    assert len(calls) == 3


def test_an_open_breaker_still_returns_the_documents_in_retrieval_order(monkeypatch):
    _scripted(monkeypatch, [httpx.ReadTimeout("slow")])
    r, _ = _reranker(breaker_failures=1, top_k=2, monotonic=Clock())
    r.run(query="q", documents=DOCS)

    out = r.run(query="q", documents=DOCS)

    assert out["reranker_degraded"] is True and out["degraded_reason"] == "circuit_open"
    assert [d.id for d in out["documents"]] == ["a", "b"]


def test_a_success_between_failures_keeps_the_breaker_closed(monkeypatch):
    timeout = httpx.ReadTimeout("slow")
    calls = _scripted(monkeypatch, [timeout, timeout, (200, OK_BODY), timeout, timeout])
    r, _ = _reranker(breaker_failures=3, monotonic=Clock())

    reasons = [r.run(query="q", documents=DOCS)["degraded_reason"] for _ in range(5)]

    assert reasons == ["unavailable", "unavailable", None, "unavailable", "unavailable"]
    assert len(calls) == 5


def test_requests_lmforge_refuses_for_their_size_do_not_open_the_breaker(monkeypatch):
    too_long = (400, {"error": {"code": "query_too_long"}})
    calls = _scripted(monkeypatch, [too_long] * 4)
    r, _ = _reranker(breaker_failures=2, monotonic=Clock())

    reasons = [r.run(query="q", documents=DOCS)["degraded_reason"] for _ in range(4)]

    assert reasons == ["query_too_long"] * 4
    assert len(calls) == 4


def test_after_the_open_period_one_probe_is_sent_and_success_closes_the_breaker(monkeypatch):
    calls = _scripted(monkeypatch, [httpx.ReadTimeout("slow"), (200, OK_BODY), (200, OK_BODY)])
    clock = Clock()
    r, _ = _reranker(breaker_failures=1, breaker_open_s=30.0, monotonic=clock)
    r.run(query="q", documents=DOCS)

    clock.now += 29.9
    assert r.run(query="q", documents=DOCS)["degraded_reason"] == "circuit_open"
    clock.now += 0.2
    assert r.run(query="q", documents=DOCS)["reranker_degraded"] is False
    assert r.run(query="q", documents=DOCS)["reranker_degraded"] is False
    assert len(calls) == 3


def test_a_failed_probe_opens_the_breaker_for_another_period(monkeypatch):
    calls = _scripted(monkeypatch, [httpx.ReadTimeout("slow")] * 2)
    clock = Clock()
    r, _ = _reranker(breaker_failures=1, breaker_open_s=30.0, monotonic=clock)
    r.run(query="q", documents=DOCS)

    clock.now += 31
    assert r.run(query="q", documents=DOCS)["degraded_reason"] == "unavailable"  # the probe
    clock.now += 29
    assert r.run(query="q", documents=DOCS)["degraded_reason"] == "circuit_open"
    assert len(calls) == 2


def test_only_one_probe_is_in_flight_while_the_breaker_is_half_open():
    from src.components.circuit_breaker import CALL, PROBE, CircuitBreaker

    clock = Clock()
    breaker = CircuitBreaker("t", failure_threshold=1, open_seconds=30.0, monotonic=clock)
    assert breaker.allow() == CALL
    breaker.record_failure(CALL)
    clock.now += 31

    assert breaker.allow() == PROBE
    assert breaker.allow() is None  # everyone else, until the probe reports
    breaker.record_success(PROBE)
    assert breaker.allow() == CALL


def test_a_call_admitted_before_the_breaker_opened_cannot_release_or_extend_it():
    from src.components.circuit_breaker import CALL, PROBE, CircuitBreaker

    clock = Clock()
    breaker = CircuitBreaker("t", failure_threshold=1, open_seconds=30.0, monotonic=clock)
    slow_call = breaker.allow()  # admitted while closed, still running
    breaker.record_failure(breaker.allow())  # another call opens the breaker
    clock.now += 31
    assert breaker.allow() == PROBE

    breaker.record_failure(slow_call)  # the old call fails now
    assert breaker.allow() is None  # the probe slot is still taken, no second probe
    breaker.record_success(CALL)  # nor does an old success close it
    assert breaker.allow() is None

    breaker.record_failure(PROBE)
    clock.now += 29
    assert breaker.allow() is None  # open for a full period from the probe's failure
    clock.now += 2
    assert breaker.allow() == PROBE


def test_breaker_permits_are_handed_out_once_under_real_threads():
    from concurrent.futures import ThreadPoolExecutor

    from src.components.circuit_breaker import PROBE, CircuitBreaker

    clock = Clock()
    breaker = CircuitBreaker("t", failure_threshold=1, open_seconds=30.0, monotonic=clock)
    breaker.record_failure(breaker.allow())
    clock.now += 31

    with ThreadPoolExecutor(max_workers=16) as pool:
        permits = list(pool.map(lambda _: breaker.allow(), range(200)))

    assert permits.count(PROBE) == 1
    assert permits.count(None) == 199


def test_one_rerank_has_one_deadline_and_a_retry_gets_only_what_is_left(monkeypatch):
    clock = Clock()
    timeouts = []

    def fake_post(self, url, json=None, timeout=None, **_):  # noqa: A002
        timeouts.append((timeout.connect, timeout.read))
        clock.now += 14.0  # LMForge takes 14 s to say 503
        return httpx.Response(503, json={"error": {}}, request=httpx.Request("POST", url))

    monkeypatch.setattr(httpx.Client, "post", fake_post)
    slept = []

    def sleep(seconds):
        slept.append(seconds)
        clock.now += seconds

    r, _ = _reranker(
        timeout=15.0, connect_timeout=2.0, retry_backoff_s=0.2, monotonic=clock, sleep=sleep
    )

    out = r.run(query="q", documents=DOCS)

    assert out["degraded_reason"] == "http_503"
    assert timeouts[0] == (2.0, 15.0)
    assert timeouts[1] == (pytest.approx(0.9), pytest.approx(0.9))  # 15 - 14 - 0.1
    assert slept == [0.1]


def test_no_retry_is_started_once_the_deadline_has_passed(monkeypatch):
    clock = Clock()
    calls = []

    def fake_post(self, url, json=None, timeout=None, **_):  # noqa: A002
        calls.append(1)
        clock.now += 15.0
        return httpx.Response(503, json={"error": {}}, request=httpx.Request("POST", url))

    monkeypatch.setattr(httpx.Client, "post", fake_post)
    r, slept = _reranker(timeout=15.0, monotonic=clock)

    out = r.run(query="q", documents=DOCS)

    assert out["degraded_reason"] == "unavailable"
    assert len(calls) == 1 and slept == []


@pytest.mark.parametrize(
    "exc", [httpx.ReadError("reset"), httpx.RemoteProtocolError("closed"), httpx.WriteTimeout("w")]
)
def test_a_connection_lost_after_the_request_was_sent_is_not_retried(monkeypatch, exc):
    calls = _scripted(monkeypatch, [exc])
    r, slept = _reranker()

    assert r.run(query="q", documents=DOCS)["degraded_reason"] == "unavailable"
    assert len(calls) == 1 and slept == []


def test_an_unknown_400_is_about_one_request_and_does_not_open_the_breaker(monkeypatch):
    calls = _scripted(monkeypatch, [(400, {"error": {"code": "something_new"}})] * 3)
    r, _ = _reranker(breaker_failures=2, monotonic=Clock())

    reasons = [r.run(query="q", documents=DOCS)["degraded_reason"] for _ in range(3)]

    assert reasons == ["http_400"] * 3 and len(calls) == 3


def test_breaker_settings_that_cannot_work_are_refused():
    from src.components.circuit_breaker import CircuitBreaker

    with pytest.raises(ValueError):
        CircuitBreaker("t", failure_threshold=0, open_seconds=30.0)
    with pytest.raises(ValueError):
        CircuitBreaker("t", failure_threshold=1, open_seconds=0)


def test_a_200_that_is_not_the_contract_degrades_and_counts_as_a_failure(monkeypatch):
    broken = (200, {"score_type": "probability", "results": [{"index": 99, "relevance_score": 1}]})
    calls = _scripted(monkeypatch, [broken, (200, OK_BODY)])
    clock = Clock()
    r, _ = _reranker(breaker_failures=1, breaker_open_s=30.0, monotonic=clock)

    assert r.run(query="q", documents=DOCS)["degraded_reason"] == "invalid_response"
    assert r.run(query="q", documents=DOCS)["degraded_reason"] == "circuit_open"
    clock.now += 31
    assert r.run(query="q", documents=DOCS)["reranker_degraded"] is False  # the probe is answered
    assert len(calls) == 2
