"""
Langfuse traces of RAG queries.

One Langfuse trace per query: a single root observation that holds the question, and the answer
or the error code once the query ends. Langfuse's SDK is built on OpenTelemetry, and so is the
request tracing of this service (docintel_common.telemetry, to Tempo). The two are kept apart on
purpose:

  - Langfuse gets a tracer provider of its own. A Langfuse observation holds the question and
    the answer; on the process-wide provider it would be exported to Tempo as well, and the
    service's HTTP spans would be offered to Langfuse.
  - The trace id is derived from the request id and passed in explicitly, so the observation is
    a root: it is not a child of the request's server span, and whether that request is sampled
    for Tempo does not decide whether Langfuse records the query.

The id of the trace, not the request id, is what a deep link needs
(`{langfuse_host}/trace/{trace_id}`): Langfuse accepts only 32 lowercase hex characters.
"""

import logging
from typing import Any

from .config import Settings, get_settings

logger = logging.getLogger(__name__)


class QueryTrace:
    """The trace of one query. Every method does nothing when Langfuse is off."""

    def __init__(self, observation: Any | None = None, trace_id: str = "") -> None:
        self._observation = observation
        self.trace_id = trace_id

    def update(self, output: dict[str, Any]) -> None:
        if self._observation is not None:
            self._observation.update(output=output)

    def error(self, code: str) -> None:
        if self._observation is not None:
            self._observation.update(level="ERROR", status_message=code)

    def end(self) -> None:
        """Close the observation; only then is it sent. Safe to call more than once."""
        observation, self._observation = self._observation, None
        if observation is not None:
            observation.end()


class LangfuseTracer:
    """
    Service-scoped Langfuse client: one at start-up (on app.state), `start_trace` per query.

    `span_exporter` replaces the exporter to Langfuse (tests).
    """

    def __init__(
        self, settings: Settings | None = None, *, span_exporter: Any | None = None
    ) -> None:
        self._client: Any | None = None
        cfg = settings or get_settings()

        if not cfg.langfuse_enabled:
            logger.info("Langfuse tracing disabled (no credentials)")
            return
        try:
            from langfuse import Langfuse
            from opentelemetry.sdk.trace import TracerProvider

            self._client = Langfuse(
                public_key=cfg.langfuse_public_key,
                secret_key=cfg.langfuse_secret_key,
                base_url=cfg.langfuse_host,
                # Not the process-wide provider: see the module docstring.
                tracer_provider=TracerProvider(),
                span_exporter=span_exporter,
            )
            logger.info("Langfuse tracing enabled (host=%s)", cfg.langfuse_host)
        except Exception as exc:
            logger.warning("Langfuse init failed, tracing disabled: %s", exc)

    @property
    def enabled(self) -> bool:
        return self._client is not None

    def start_trace(
        self,
        name: str,
        request_id: str,
        inputs: dict[str, Any] | None = None,
        user_id: str | None = None,
        session_id: str | None = None,
        tags: list[str] | None = None,
    ) -> QueryTrace:
        """
        Open the trace of one query. The caller owns the result and must call `end()` on it,
        whichever way the query ends. The trace id is a function of `request_id`, so a retried
        lookup finds the same trace.
        """
        if self._client is None:
            return QueryTrace()
        try:
            from langfuse import propagate_attributes

            trace_id = self._client.create_trace_id(seed=request_id)
            # Trace-level attributes are copied onto observations started inside this block.
            with propagate_attributes(
                trace_name=name, user_id=user_id, session_id=session_id, tags=tags or None
            ):
                observation = self._client.start_observation(
                    trace_context={"trace_id": trace_id},
                    name=name,
                    as_type="span",
                    input=inputs or {},
                )
            return QueryTrace(observation, trace_id)
        except Exception as exc:
            # A trace is never worth a failed query.
            logger.warning("Langfuse trace not started: %s", exc)
            return QueryTrace()

    def flush(self) -> None:
        if self._client is not None:
            self._client.flush()

    def shutdown(self) -> None:
        """Send what is buffered and stop the client's threads."""
        if self._client is not None:
            try:
                self._client.shutdown()
            except Exception as exc:
                logger.warning("Langfuse shutdown failed: %s", exc)
