"""
Unit tests for analytics-service-py endpoints.
Mocks ClickHouse to avoid external dependencies.
"""
import hashlib
import hmac
import time

import pytest
from fastapi.testclient import TestClient
from unittest.mock import AsyncMock, MagicMock, patch

from prometheus_client import REGISTRY

from src.config import get_settings
from src.main import app
from docintel_common.identity_testing import TestGateway, TestService
from tests.auth_headers import (
    ADMIN_SERVICE,
    AUDIENCE,
    GATEWAY,
    gateway_headers,
    service_headers,
)

# Every aggregate read; each one scopes through _resolve_tenant.
READ_PATHS = sorted(
    path
    for path, operations in app.openapi()["paths"].items()
    if path.startswith("/analytics/") and "get" in operations
)


@pytest.fixture(autouse=True)
def internal_secret(monkeypatch):
    monkeypatch.setenv("INTERNAL_SERVICE_PUBLIC_KEYS", ADMIN_SERVICE.public_keys_entry)
    monkeypatch.setenv("INTERNAL_IDENTITY_PUBLIC_KEYS", GATEWAY.public_keys_value)
    get_settings.cache_clear()
    yield
    get_settings.cache_clear()


@pytest.fixture
def client():
    return TestClient(app)


@pytest.fixture(autouse=True)
def mock_clickhouse():
    """Replace ClickHouse client with a mock so tests run without a live CH instance."""
    mock_client = MagicMock()
    # Default return for INSERT operations
    mock_client.insert.return_value = None
    with patch("src.main.get_client", return_value=mock_client), \
         patch("src.db.ensure_schema"):
        yield mock_client


class TestHealthEndpoint:
    def test_health_connected(self, client, mock_clickhouse):
        mock_clickhouse.command.return_value = 1
        resp = client.get("/health")
        assert resp.status_code == 200
        body = resp.json()
        assert body["status"] == "healthy"
        assert body["clickhouse"] == "connected"

    def test_health_says_the_schema_is_retrying_until_the_retry_has_succeeded(self, client, mock_clickhouse):
        class Task:
            finished = False

            def done(self):
                return self.finished

        task = Task()
        app.state.schema_task = task
        try:
            assert client.get("/health").json()["schema"] == "retrying"
            task.finished = True
            assert client.get("/health").json()["schema"] == "ready"
        finally:
            app.state.schema_task = None

    def test_the_service_starts_and_stops_with_clickhouse_refusing_and_reports_the_retention_missing(
        self, mock_clickhouse
    ):
        with patch("src.db.ensure_schema", side_effect=ConnectionError("ClickHouse is down")), \
             patch("src.main.AnalyticsStreamConsumer") as consumer:
            consumer.return_value.run = AsyncMock()
            with TestClient(app) as started:
                assert started.get("/health").json()["schema"] == "retrying"
                assert REGISTRY.get_sample_value("analytics_retention_applied") == 0
                task = app.state.schema_task
            assert task.done()

    def test_health_degraded_when_ch_fails(self, client, mock_clickhouse):
        mock_clickhouse.command.side_effect = RuntimeError("connection refused")
        resp = client.get("/health")
        assert resp.status_code == 200
        body = resp.json()
        assert body["status"] == "degraded"
        assert "error" in body["clickhouse"]


class TestQueryEventIngestion:
    def test_ingest_query_event(self, client, mock_clickhouse):
        payload = {
            "query_id": "q1",
            "tenant_id": "alpha",
            "user_id": "u1",
            "latency_ms": 123,
            "model_used": "qwen3.5:4b",
            "cache_hit": False,
            "source_count": 5,
        }
        resp = client.post("/events/query", json=payload, headers=gateway_headers("alpha"))
        assert resp.status_code == 202
        mock_clickhouse.insert.assert_called_once()
        call_kwargs = mock_clickhouse.insert.call_args
        assert "query_events" in call_kwargs[0][0]
        # Verify thinking_truncated is included in the insert column list
        columns = call_kwargs[1].get("column_names") or call_kwargs[0][2]
        assert "thinking_truncated" in columns

    def test_ingest_query_event_with_thinking_truncated_true(self, client, mock_clickhouse):
        payload = {
            "query_id": "q-trunc", "tenant_id": "alpha", "user_id": "u1",
            "latency_ms": 180000, "model_used": "qwen3.5:4b",
            "cache_hit": False, "source_count": 5,
            "thinking_truncated": True,
        }
        resp = client.post("/events/query", json=payload, headers=gateway_headers("alpha"))
        assert resp.status_code == 202
        call_kwargs = mock_clickhouse.insert.call_args
        row = call_kwargs[0][1][0]
        columns = call_kwargs[1].get("column_names") or call_kwargs[0][2]
        # thinking_truncated value must be True in the inserted row
        assert row[columns.index("thinking_truncated")] is True

    def test_ingest_query_event_includes_tokens_and_cost(self, client, mock_clickhouse):
        """A5: prompt/completion tokens and cost_usd are inserted alongside the event."""
        payload = {
            "query_id": "q-cost", "tenant_id": "alpha", "user_id": "u1",
            "latency_ms": 500, "model_used": "qwen3.5:4b",
            "cache_hit": False, "source_count": 3,
            "prompt_tokens": 120, "completion_tokens": 45, "cost_usd": 0.0021,
        }
        resp = client.post("/events/query", json=payload, headers=gateway_headers("alpha"))
        assert resp.status_code == 202
        call_kwargs = mock_clickhouse.insert.call_args
        row = call_kwargs[0][1][0]
        columns = call_kwargs[1].get("column_names") or call_kwargs[0][2]
        assert row[columns.index("prompt_tokens")] == 120
        assert row[columns.index("completion_tokens")] == 45
        assert row[columns.index("cost_usd")] == pytest.approx(0.0021)

    def test_ingest_query_event_defaults_tokens_and_cost_to_zero(self, client, mock_clickhouse):
        """Older callers that don't send token fields still insert cleanly with defaults."""
        payload = {
            "query_id": "q-notokens", "tenant_id": "alpha", "user_id": "u1",
            "latency_ms": 100, "model_used": "qwen3.5:4b",
            "cache_hit": False, "source_count": 1,
        }
        resp = client.post("/events/query", json=payload, headers=gateway_headers("alpha"))
        assert resp.status_code == 202
        call_kwargs = mock_clickhouse.insert.call_args
        row = call_kwargs[0][1][0]
        columns = call_kwargs[1].get("column_names") or call_kwargs[0][2]
        assert row[columns.index("prompt_tokens")] == 0
        assert row[columns.index("completion_tokens")] == 0
        assert row[columns.index("cost_usd")] == 0.0

    def test_ingest_query_event_ch_failure_returns_500(self, client, mock_clickhouse):
        mock_clickhouse.insert.side_effect = RuntimeError("CH down")
        payload = {
            "query_id": "q2", "tenant_id": "alpha", "user_id": "u2",
            "latency_ms": 0, "model_used": "none", "cache_hit": False, "source_count": 0,
        }
        resp = client.post("/events/query", json=payload, headers=gateway_headers("alpha"))
        assert resp.status_code == 500


class TestFeedbackEventIngestion:
    def test_ingest_feedback_event(self, client, mock_clickhouse):
        payload = {
            "query_id": "q1",
            "tenant_id": "alpha",
            "user_id": "u1",
            "liked": True,
            "comment": "great answer",
        }
        resp = client.post("/events/feedback", json=payload, headers=gateway_headers("alpha"))
        assert resp.status_code == 202
        mock_clickhouse.insert.assert_called_once()
        call_kwargs = mock_clickhouse.insert.call_args
        assert "feedback_events" in call_kwargs[0][0]

    def test_feedback_is_stored_under_the_signed_user_not_the_body_user(
        self, client, mock_clickhouse
    ):
        payload = {"query_id": "q1", "tenant_id": "beta", "user_id": "someone-else", "liked": False}

        resp = client.post(
            "/events/feedback", json=payload, headers=gateway_headers("alpha", user_id="u1")
        )

        assert resp.status_code == 202
        row = mock_clickhouse.insert.call_args.args[1][0]
        assert (row[1], row[2]) == ("alpha", "u1")

    # Credentials are built inside the test: a token signed at collection time would have
    # expired by the time a slow run reaches it.
    @pytest.mark.parametrize(
        "credential",
        [lambda: service_headers("alpha"), lambda: gateway_headers("alpha", user_id="")],
        ids=["service", "gateway-without-user"],
    )
    def test_feedback_without_a_signed_user_is_refused(self, client, mock_clickhouse, credential):
        # The body names a user; only the signed identity counts.
        payload = {"query_id": "q1", "user_id": "u1", "liked": True}

        resp = client.post("/events/feedback", json=payload, headers=credential())

        assert resp.status_code == 403
        assert resp.json()["code"] == "USER_IDENTITY_MISSING"
        mock_clickhouse.insert.assert_not_called()

    def test_a_service_callers_unsigned_user_header_is_not_used(self, client, mock_clickhouse):
        resp = client.post(
            "/events/feedback",
            json={"query_id": "q1", "liked": True},
            headers=service_headers("alpha") | {"X-User-Id": "u1"},
        )

        assert resp.status_code == 403
        mock_clickhouse.insert.assert_not_called()

    @pytest.mark.parametrize("path", ["/events/feedback", "/events/query"])
    def test_an_event_without_a_tenant_is_refused(self, client, mock_clickhouse, path):
        resp = client.post(path, json={"query_id": "q1"}, headers=service_headers(""))

        assert resp.status_code == 403
        assert resp.json()["code"] == "TENANT_IDENTITY_MISSING"
        mock_clickhouse.insert.assert_not_called()


class TestQueryEventUser:
    def test_a_query_event_is_stored_under_the_signed_user_not_the_body_user(
        self, client, mock_clickhouse
    ):
        payload = {"query_id": "q1", "user_id": "someone-else"}

        resp = client.post(
            "/events/query", json=payload, headers=gateway_headers("alpha", user_id="u1")
        )

        assert resp.status_code == 202
        row = mock_clickhouse.insert.call_args.args[1][0]
        assert (row[1], row[2]) == ("alpha", "u1")

    def test_a_service_callers_query_event_has_no_user(self, client, mock_clickhouse):
        payload = {"query_id": "q1", "user_id": "someone-else"}

        resp = client.post(
            "/events/query", json=payload, headers=service_headers("alpha") | {"X-User-Id": "u1"}
        )

        assert resp.status_code == 202
        row = mock_clickhouse.insert.call_args.args[1][0]
        assert (row[1], row[2]) == ("alpha", "")


class TestAnalyticsEndpoints:
    def _mock_query_result(self, mock_ch, row):
        result = MagicMock()
        result.first_row = row
        mock_ch.query.return_value = result

    def test_feedback_summary_for_a_platform_admin_is_global(self, client, mock_clickhouse):
        self._mock_query_result(mock_clickhouse, (10, 2, 12))
        resp = client.get(
            "/analytics/feedback/summary",
            headers=gateway_headers("alpha", role="platform_admin"),
        )
        assert resp.status_code == 200
        body = resp.json()
        assert body["liked"] == 10
        assert body["disliked"] == 2
        assert body["total"] == 12
        # Should NOT include a tenant_id param in the query
        call_args = mock_clickhouse.query.call_args
        assert "parameters" not in call_args.kwargs or call_args.kwargs.get("parameters") is None

    def test_feedback_summary_with_header_tenant(self, client, mock_clickhouse):
        self._mock_query_result(mock_clickhouse, (5, 1, 6))
        resp = client.get(
            "/analytics/feedback/summary",
            headers=gateway_headers("alpha"),
        )
        assert resp.status_code == 200
        call_args = mock_clickhouse.query.call_args
        assert call_args.kwargs.get("parameters") == {"tenant_id": "alpha"}

    def test_queries_summary(self, client, mock_clickhouse):
        self._mock_query_result(mock_clickhouse, (100, 1250.5, 0.3))
        resp = client.get("/analytics/queries/summary", headers=gateway_headers("alpha"))
        assert resp.status_code == 200
        body = resp.json()
        assert body["total_queries"] == 100
        assert body["avg_latency_ms"] == 1250.5
        assert body["cache_hit_rate"] == 0.3

    def test_queries_summary_ch_failure(self, client, mock_clickhouse):
        mock_clickhouse.query.side_effect = RuntimeError("CH timeout")
        resp = client.get("/analytics/queries/summary", headers=gateway_headers("alpha"))
        assert resp.status_code == 500


class TestRoleAwareTenantScoping:
    """
    Ported from the Kotlin analytics-service: platform_admin gets global
    aggregates; every other role is forced to their own tenant (X-Tenant-Id
    header) regardless of what the tenant_id query parameter says.
    """

    def _mock_query_result(self, mock_ch, row):
        result = MagicMock()
        result.first_row = row
        mock_ch.query.return_value = result

    def test_platform_admin_sees_global_stats_ignoring_tenant_header(self, client, mock_clickhouse):
        self._mock_query_result(mock_clickhouse, (100, 1250.5, 0.3))
        resp = client.get(
            "/analytics/queries/summary",
            headers=gateway_headers("alpha", role="platform_admin"),
        )
        assert resp.status_code == 200
        call_args = mock_clickhouse.query.call_args
        assert "parameters" not in call_args.kwargs or call_args.kwargs.get("parameters") is None

    def test_tenant_admin_forced_to_own_tenant_header(self, client, mock_clickhouse):
        self._mock_query_result(mock_clickhouse, (5, 200.0, 0.1))
        resp = client.get(
            "/analytics/queries/summary",
            headers=gateway_headers("alpha", role="tenant_admin"),
        )
        assert resp.status_code == 200
        call_args = mock_clickhouse.query.call_args
        assert call_args.kwargs.get("parameters") == {"tenant_id": "alpha"}

    def test_caller_without_a_role_is_scoped_to_its_tenant(self, client, mock_clickhouse):
        """admin-service sends a service token and no X-User-Role."""
        self._mock_query_result(mock_clickhouse, (5, 200.0, 0.1))
        resp = client.get("/analytics/queries/summary", headers=service_headers("alpha"))
        assert resp.status_code == 200
        assert mock_clickhouse.query.call_args.kwargs.get("parameters") == {"tenant_id": "alpha"}

    @pytest.mark.parametrize("role", ["tenant_admin", "tenant_user", "PLATFORM_ADMIN", "admin", ""])
    def test_any_role_but_platform_admin_is_scoped_to_its_tenant(self, client, mock_clickhouse, role):
        self._mock_query_result(mock_clickhouse, (5, 200.0, 0.1))
        resp = client.get("/analytics/queries/summary", headers=gateway_headers("alpha", role=role))
        assert resp.status_code == 200
        assert mock_clickhouse.query.call_args.kwargs.get("parameters") == {"tenant_id": "alpha"}

    def test_default_is_an_ordinary_tenant(self, client, mock_clickhouse):
        self._mock_query_result(mock_clickhouse, (5, 200.0, 0.1))
        resp = client.get("/analytics/queries/summary", headers=gateway_headers("default"))
        assert resp.status_code == 200
        assert mock_clickhouse.query.call_args.kwargs.get("parameters") == {"tenant_id": "default"}

    @pytest.mark.parametrize("path", READ_PATHS)
    def test_every_read_without_a_tenant_is_refused(self, client, mock_clickhouse, path):
        """A signed call with no X-Tenant-Id and no platform_admin role must not fall back to
        global aggregates."""
        resp = client.get(path, headers=service_headers(""))
        assert resp.status_code == 403
        mock_clickhouse.query.assert_not_called()

    def test_tenant_admin_cannot_escalate_via_query_param(self, client, mock_clickhouse):
        """A tenant_admin passing ?tenant_id=beta must still be scoped to their
        own X-Tenant-Id header (alpha), never the query-param value."""
        self._mock_query_result(mock_clickhouse, (5, 200.0, 0.1))
        resp = client.get(
            "/analytics/queries/summary",
            params={"tenant_id": "beta"},
            headers=gateway_headers("alpha", role="tenant_admin"),
        )
        assert resp.status_code == 200
        call_args = mock_clickhouse.query.call_args
        assert call_args.kwargs.get("parameters") == {"tenant_id": "alpha"}


class TestQueryEventIngestionInsightsFields:
    """B1/B3/B4 — new columns (query_text, retrieval_mode, rerank counts,
    reranker_degraded, trace_id) must round-trip through the insert."""

    def test_insight_fields_included_in_insert(self, client, mock_clickhouse):
        payload = {
            "query_id": "q-insights", "tenant_id": "alpha", "user_id": "u1",
            "latency_ms": 250, "model_used": "qwen3.5:4b",
            "cache_hit": False, "source_count": 3,
            "query_text": "What is the refund policy?",
            "retrieval_mode": "hybrid",
            "rerank_candidates_in": 20,
            "rerank_candidates_out": 5,
            "reranker_degraded": False,
            "trace_id": "trace-abc-123",
        }
        resp = client.post("/events/query", json=payload, headers=gateway_headers("alpha"))
        assert resp.status_code == 202
        call_kwargs = mock_clickhouse.insert.call_args
        row = call_kwargs[0][1][0]
        columns = call_kwargs[1].get("column_names") or call_kwargs[0][2]
        assert row[columns.index("query_text")] == "What is the refund policy?"
        assert row[columns.index("retrieval_mode")] == "hybrid"
        assert row[columns.index("rerank_candidates_in")] == 20
        assert row[columns.index("rerank_candidates_out")] == 5
        assert row[columns.index("reranker_degraded")] is False
        assert row[columns.index("trace_id")] == "trace-abc-123"

    def test_insight_fields_default_when_absent(self, client, mock_clickhouse):
        payload = {
            "query_id": "q-old", "tenant_id": "alpha", "user_id": "u1",
            "latency_ms": 100, "model_used": "qwen3.5:4b",
            "cache_hit": False, "source_count": 1,
        }
        resp = client.post("/events/query", json=payload, headers=gateway_headers("alpha"))
        assert resp.status_code == 202
        call_kwargs = mock_clickhouse.insert.call_args
        row = call_kwargs[0][1][0]
        columns = call_kwargs[1].get("column_names") or call_kwargs[0][2]
        assert row[columns.index("query_text")] == ""
        assert row[columns.index("retrieval_mode")] == ""
        assert row[columns.index("trace_id")] == ""


class TestFeedbackEventReviewFields:
    def test_review_fields_included_in_insert(self, client, mock_clickhouse):
        payload = {
            "query_id": "q1", "tenant_id": "alpha", "user_id": "u1",
            "liked": False, "comment": "wrong answer",
            "query_text": "What is the refund policy?",
            "answer_text": "The refund policy is 30 days.",
            "sources_json": '[{"filename": "policy.pdf", "score": 0.9}]',
        }
        resp = client.post("/events/feedback", json=payload, headers=gateway_headers("alpha"))
        assert resp.status_code == 202
        call_kwargs = mock_clickhouse.insert.call_args
        row = call_kwargs[0][1][0]
        columns = call_kwargs[1].get("column_names") or call_kwargs[0][2]
        assert row[columns.index("query_text")] == "What is the refund policy?"
        assert row[columns.index("answer_text")] == "The refund policy is 30 days."
        assert "policy.pdf" in row[columns.index("sources_json")]


class TestAnalyticsUsageEndpoint:
    def test_usage_returns_expected_shape(self, client, mock_clickhouse):
        result = MagicMock()
        result.first_row = (42, 7, 120.0, 480.0, 0.35)
        mock_clickhouse.query.return_value = result
        resp = client.get("/analytics/usage", params={"window": "7d"}, headers=gateway_headers("alpha"))
        assert resp.status_code == 200
        body = resp.json()
        assert body["total_queries"] == 42
        assert body["unique_users"] == 7
        assert body["p50_latency_ms"] == 120.0
        assert body["p95_latency_ms"] == 480.0
        assert body["cache_hit_rate"] == 0.35

    def test_usage_zero_queries_no_divide_by_zero_error(self, client, mock_clickhouse):
        result = MagicMock()
        result.first_row = (0, 0, 0.0, 0.0, 0.0)
        mock_clickhouse.query.return_value = result
        resp = client.get("/analytics/usage", headers=gateway_headers("alpha"))
        assert resp.status_code == 200
        assert resp.json()["cache_hit_rate"] == 0.0

    def test_usage_scoped_to_tenant_header(self, client, mock_clickhouse):
        result = MagicMock()
        result.first_row = (5, 2, 100.0, 200.0, 0.1)
        mock_clickhouse.query.return_value = result
        resp = client.get("/analytics/usage", headers=gateway_headers("alpha", role="tenant_admin"))
        assert resp.status_code == 200
        call_args = mock_clickhouse.query.call_args
        assert call_args.kwargs.get("parameters", {}).get("tenant_id") == "alpha"

    def test_usage_ch_failure_returns_500(self, client, mock_clickhouse):
        mock_clickhouse.query.side_effect = RuntimeError("CH down")
        resp = client.get("/analytics/usage", headers=gateway_headers("alpha"))
        assert resp.status_code == 500


class TestAnalyticsQualityEndpoint:
    def test_quality_returns_expected_shape(self, client, mock_clickhouse):
        summary_result = MagicMock()
        summary_result.first_row = (100, 10, 4)
        feedback_result = MagicMock()
        feedback_result.first_row = (8, 2, 10)
        ts_result = MagicMock()
        ts_result.result_rows = [("2026-08-01 00:00:00", 50, 5, 2)]

        mock_clickhouse.query.side_effect = [summary_result, feedback_result, ts_result]
        resp = client.get("/analytics/quality", params={"window": "7d"}, headers=gateway_headers("alpha"))
        assert resp.status_code == 200
        body = resp.json()
        assert body["total_queries"] == 100
        assert body["abstention_rate"] == 0.1
        assert body["reranker_degraded_count"] == 4
        assert body["feedback"]["likes"] == 8
        assert body["feedback"]["dislikes"] == 2
        assert body["feedback"]["like_rate"] == 0.8
        assert len(body["timeseries"]) == 1
        assert body["timeseries"][0]["abstention_rate"] == 0.1

    def test_quality_ch_failure_returns_500(self, client, mock_clickhouse):
        mock_clickhouse.query.side_effect = RuntimeError("CH down")
        resp = client.get("/analytics/quality", headers=gateway_headers("alpha"))
        assert resp.status_code == 500


class TestAnalyticsTopQueriesEndpoint:
    def test_top_queries_returns_frequent_and_zero_result(self, client, mock_clickhouse):
        frequent_result = MagicMock()
        frequent_result.result_rows = [("what is the refund policy", 12)]
        zero_result = MagicMock()
        zero_result.result_rows = [("does this cover quantum computing", 3)]
        mock_clickhouse.query.side_effect = [frequent_result, zero_result]

        resp = client.get("/analytics/top-queries", params={"window": "7d"}, headers=gateway_headers("alpha"))
        assert resp.status_code == 200
        body = resp.json()
        assert body["frequent_queries"] == [{"query_text": "what is the refund policy", "count": 12}]
        assert body["zero_result_queries"] == [{"query_text": "does this cover quantum computing", "count": 3}]

    def test_top_queries_limit_clamped(self, client, mock_clickhouse):
        empty = MagicMock()
        empty.result_rows = []
        mock_clickhouse.query.side_effect = [empty, empty]
        resp = client.get("/analytics/top-queries", params={"limit": 9999}, headers=gateway_headers("alpha"))
        assert resp.status_code == 200


class TestAnalyticsFeedbackListEndpoint:
    def test_feedback_list_returns_items_with_trace_url(self, client, mock_clickhouse):
        count_result = MagicMock()
        count_result.first_row = (1,)
        rows_result = MagicMock()
        rows_result.result_rows = [(
            "q1", "alpha", "u1", False, "wrong answer",
            "What is the refund policy?", "30 days.", "[]",
            "2026-08-01 00:00:00", "trace-abc-123",
        )]
        mock_clickhouse.query.side_effect = [count_result, rows_result]

        resp = client.get("/analytics/feedback", params={"page": 0, "liked": False}, headers=gateway_headers("alpha"))
        assert resp.status_code == 200
        body = resp.json()
        assert body["total"] == 1
        assert len(body["items"]) == 1
        item = body["items"][0]
        assert item["query_text"] == "What is the refund policy?"
        assert item["trace_id"] == "trace-abc-123"
        assert item["trace_url"] == "http://localhost:3000/trace/trace-abc-123"

    def test_feedback_list_no_trace_url_when_trace_id_empty(self, client, mock_clickhouse):
        count_result = MagicMock()
        count_result.first_row = (1,)
        rows_result = MagicMock()
        rows_result.result_rows = [(
            "q2", "alpha", "u1", True, None,
            "Question", "Answer", "[]",
            "2026-08-01 00:00:00", "",
        )]
        mock_clickhouse.query.side_effect = [count_result, rows_result]

        resp = client.get("/analytics/feedback", headers=gateway_headers("alpha"))
        assert resp.status_code == 200
        body_item = resp.json()["items"][0]
        assert body_item["trace_url"] is None

    def test_feedback_list_ch_failure_returns_500(self, client, mock_clickhouse):
        mock_clickhouse.query.side_effect = RuntimeError("CH down")
        resp = client.get("/analytics/feedback", headers=gateway_headers("alpha"))
        assert resp.status_code == 500


class TestSqlInjectionProtection:
    """Ensure tenant_id from X-Tenant-Id header is parameterized, not interpolated."""

    def _mock_query_result(self, mock_ch, row):
        result = MagicMock()
        result.first_row = row
        mock_ch.query.return_value = result

    def test_malicious_tenant_id_not_interpolated(self, client, mock_clickhouse):
        self._mock_query_result(mock_clickhouse, (0, 0, 0))
        malicious = "'; DROP TABLE feedback_events; --"
        resp = client.get(
            "/analytics/feedback/summary",
            headers=gateway_headers(malicious),
        )
        assert resp.status_code == 200
        call_args = mock_clickhouse.query.call_args
        # The malicious string must appear ONLY in parameters, never in the raw SQL string
        raw_sql = call_args[0][0]
        assert malicious not in raw_sql
        assert call_args.kwargs.get("parameters") == {"tenant_id": malicious}


class TestInternalToken:
    """Every route except /health and /metrics requires a valid internal token."""

    OPEN_PATHS = {"/health", "/metrics", "/openapi.json", "/docs", "/docs/oauth2-redirect", "/redoc"}

    def test_every_route_except_health_and_metrics_rejects_a_request_without_a_token(
        self, client, mock_clickhouse
    ):
        # The OpenAPI document lists every routed operation, including included routers.
        guarded = [
            (method.upper(), path)
            for path, operations in app.openapi()["paths"].items()
            if path not in self.OPEN_PATHS
            for method in operations
        ]
        assert guarded, "expected guarded routes"
        for method, path in guarded:
            resp = client.request(method, path, headers={"X-Tenant-Id": "alpha"})
            assert resp.status_code == 403, f"{method} {path} answered {resp.status_code}"
        mock_clickhouse.query.assert_not_called()
        mock_clickhouse.insert.assert_not_called()

    def test_health_and_metrics_stay_open(self, client, mock_clickhouse):
        assert client.get("/health").status_code == 200
        assert client.get("/metrics").status_code == 200

    def test_rejects_a_forged_user_id_without_a_token(self, client, mock_clickhouse):
        resp = client.get("/analytics/usage", headers={"X-User-Id": "u1", "X-Tenant-Id": "alpha"})
        assert resp.status_code == 403
        assert resp.json()["code"] == "FORBIDDEN"

    def test_rejects_a_tampered_service_token(self, client, mock_clickhouse):
        headers = service_headers("alpha")
        token = headers["X-Internal-Service-Token"]
        headers["X-Internal-Service-Token"] = token[:-1] + ("0" if token[-1] != "0" else "1")
        resp = client.get("/analytics/usage", headers=headers)
        assert resp.status_code == 403

    def test_a_tenant_header_beside_a_service_token_does_not_move_the_caller(
        self, client, mock_clickhouse
    ):
        result = MagicMock()
        result.first_row = (0, 0, 0.0, 0.0, 0.0)
        mock_clickhouse.query.return_value = result
        headers = service_headers("alpha") | {"X-Tenant-Id": "beta"}
        resp = client.get("/analytics/queries/summary", headers=headers)
        assert resp.status_code == 200
        assert mock_clickhouse.query.call_args.kwargs.get("parameters") == {"tenant_id": "alpha"}

    def test_rejects_a_service_token_signed_for_another_backend(self, client, mock_clickhouse):
        headers = ADMIN_SERVICE.headers(audience="rag-service", tenant_id="alpha")
        resp = client.get("/analytics/usage", headers=headers)
        assert resp.status_code == 403
        mock_clickhouse.query.assert_not_called()

    def test_rejects_a_service_this_backend_was_not_given_a_key_for(self, client, mock_clickhouse):
        stranger = TestService("data-loader")
        resp = client.get(
            "/analytics/usage", headers=stranger.headers(audience=AUDIENCE, tenant_id="alpha")
        )
        assert resp.status_code == 403
        mock_clickhouse.query.assert_not_called()

    def test_rejects_a_trusted_key_signing_as_another_service(self, client, mock_clickhouse):
        impostor = TestService("document-service", private_key=ADMIN_SERVICE.private_key)
        resp = client.get(
            "/analytics/usage", headers=impostor.headers(audience=AUDIENCE, tenant_id="alpha")
        )
        assert resp.status_code == 403

    def test_rejects_an_identity_token_issued_for_another_service(self, client, mock_clickhouse):
        headers = GATEWAY.headers(audience="rag-service", tenant_id="alpha", role="platform_admin")
        resp = client.get("/analytics/usage", headers=headers)
        assert resp.status_code == 403
        assert resp.json()["code"] == "FORBIDDEN"
        mock_clickhouse.query.assert_not_called()

    def test_rejects_an_expired_identity_token(self, client, mock_clickhouse):
        stale = GATEWAY.claims(audience=AUDIENCE, tenant_id="alpha", issued_at=time.time() - 600)
        resp = client.get("/analytics/usage", headers={"X-Internal-Identity": GATEWAY.sign(stale)})
        assert resp.status_code == 403
        mock_clickhouse.query.assert_not_called()

    def test_rejects_an_identity_token_signed_by_an_unknown_key(self, client, mock_clickhouse):
        headers = TestGateway().headers(audience=AUDIENCE, tenant_id="alpha")
        resp = client.get("/analytics/usage", headers=headers)
        assert resp.status_code == 403

    def test_rejects_the_retired_hmac_tokens(self, client, mock_clickhouse):
        token = hmac.new(b"the-retired-shared-secret", b":alpha:", hashlib.sha256).hexdigest()
        headers = {
            "X-Request-Id": "req-1",
            "X-Tenant-Id": "alpha",
            "X-User-Id": "u1",
            "X-Internal-Service-Token": token,
        }
        resp = client.get("/analytics/usage", headers=headers)
        assert resp.status_code == 403

    def test_a_tenant_header_beside_the_identity_token_does_not_move_the_caller(
        self, client, mock_clickhouse
    ):
        result = MagicMock()
        result.first_row = (0, 0, 0.0, 0.0, 0.0)
        mock_clickhouse.query.return_value = result
        headers = gateway_headers("alpha") | {"X-Tenant-Id": "beta"}
        resp = client.get("/analytics/queries/summary", headers=headers)
        assert resp.status_code == 200
        assert mock_clickhouse.query.call_args.kwargs.get("parameters") == {"tenant_id": "alpha"}

    @pytest.mark.parametrize(
        "credential",
        [lambda: gateway_headers("alpha", role="tenant_user"), lambda: service_headers("alpha")],
        ids=["gateway-user", "service"],
    )
    def test_a_role_header_nobody_signed_does_not_widen_the_scope(
        self, client, mock_clickhouse, credential
    ):
        result = MagicMock()
        result.first_row = (0, 0, 0.0)
        mock_clickhouse.query.return_value = result
        headers = credential() | {"X-User-Role": "platform_admin"}
        resp = client.get("/analytics/queries/summary", headers=headers)
        assert resp.status_code == 200
        assert mock_clickhouse.query.call_args.kwargs.get("parameters") == {"tenant_id": "alpha"}

    def test_accepts_a_service_token_with_a_request_id_for_tracing(self, client, mock_clickhouse):
        result = MagicMock()
        result.first_row = (0, 0, 0.0, 0.0, 0.0)
        mock_clickhouse.query.return_value = result
        headers = service_headers("alpha") | {"X-Request-Id": "req-9"}
        resp = client.get("/analytics/usage", headers=headers)
        assert resp.status_code == 200

    def test_rejects_every_service_token_when_no_service_is_trusted(
        self, client, mock_clickhouse, monkeypatch
    ):
        monkeypatch.setenv("INTERNAL_SERVICE_PUBLIC_KEYS", "")
        get_settings.cache_clear()
        resp = client.get("/analytics/usage", headers=service_headers("alpha"))
        assert resp.status_code == 403

    def test_rejects_every_request_when_the_identity_keys_are_unusable(
        self, client, mock_clickhouse, monkeypatch
    ):
        monkeypatch.setenv("INTERNAL_IDENTITY_PUBLIC_KEYS", "not-a-key")
        get_settings.cache_clear()
        for headers in (gateway_headers("alpha"), service_headers("alpha")):
            assert client.get("/analytics/usage", headers=headers).status_code == 403

    def test_does_not_start_without_an_identity_public_key(self, monkeypatch):
        monkeypatch.setenv("INTERNAL_IDENTITY_PUBLIC_KEYS", "")
        get_settings.cache_clear()
        with pytest.raises(ValueError, match="INTERNAL_IDENTITY_PUBLIC_KEYS is not set"):
            with TestClient(app):
                pass


class TestEventTenant:
    """Events are recorded under the verified X-Tenant-Id, never a tenant named in the body."""

    def _inserted_tenant(self, mock_ch) -> str:
        call_kwargs = mock_ch.insert.call_args
        row = call_kwargs[0][1][0]
        columns = call_kwargs[1].get("column_names") or call_kwargs[0][2]
        return row[columns.index("tenant_id")]

    def test_feedback_is_recorded_under_the_verified_tenant_not_the_body_tenant(
        self, client, mock_clickhouse
    ):
        payload = {"query_id": "q1", "tenant_id": "victim", "user_id": "u1", "liked": True}
        resp = client.post("/events/feedback", json=payload, headers=gateway_headers("alpha"))
        assert resp.status_code == 202
        assert self._inserted_tenant(mock_clickhouse) == "alpha"

    def test_query_event_is_recorded_under_the_verified_tenant_not_the_body_tenant(
        self, client, mock_clickhouse
    ):
        payload = {"query_id": "q1", "tenant_id": "victim"}
        resp = client.post("/events/query", json=payload, headers=gateway_headers("alpha"))
        assert resp.status_code == 202
        assert self._inserted_tenant(mock_clickhouse) == "alpha"

    def test_event_without_a_tenant_header_is_refused_even_with_a_body_tenant(
        self, client, mock_clickhouse
    ):
        payload = {"query_id": "q1", "tenant_id": "victim", "liked": False}
        resp = client.post("/events/feedback", json=payload, headers=service_headers(""))
        assert resp.status_code == 403
        mock_clickhouse.insert.assert_not_called()
