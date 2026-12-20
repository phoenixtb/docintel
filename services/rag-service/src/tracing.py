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
        self._quietly(lambda o: o.update(output=output))

    def error(self, code: str) -> None:
        self._quietly(lambda o: o.update(level="ERROR", status_message=code))

    def end(self) -> None:
        """Close the observation; only then is it sent. Safe to call more than once."""
        try:
            self._quietly(lambda o: o.end())
        finally:
            self._observation = None

    def _quietly(self, act: Any) -> None:
        # A trace is never worth a failed query.
        if self._observation is None:
            return
        try:
            act(self._observation)
        except Exception as exc:
            logger.warning("Langfuse trace not updated: %s", exc)


class LangfuseTracer:
    """
    Service-scoped Langfuse client: one at start-up (on app.state), `start_trace` per query.

    `span_exporter` replaces the exporter to Langfuse (tests).
    """

    def __init__(
        self, settings: Settings | None = None, *, span_exporter: Any | None = None
    ) -> None:
        self._client: Any | None = None
        self._provider: Any | None = None
        cfg = settings or get_settings()

        if not cfg.langfuse_enabled:
            logger.info("Langfuse tracing disabled (no credentials)")
            return
        try:
            from langfuse import Langfuse
            from opentelemetry.sdk.trace import TracerProvider
            from opentelemetry.sdk.trace.sampling import ALWAYS_ON

            # Not the process-wide provider: see the module docstring. Every query is
            # recorded: with a provider of the caller's, the SDK applies no sample rate, and
            # the sampler is named so that OTEL_TRACES_SAMPLER does not pick one.
            self._provider = TracerProvider(sampler=ALWAYS_ON)
            self._client = Langfuse(
                public_key=cfg.langfuse_public_key,
                secret_key=cfg.langfuse_secret_key,
                base_url=cfg.langfuse_host,
                tracer_provider=self._provider,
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
            from opentelemetry import context as otel_context

            trace_id = self._client.create_trace_id(seed=request_id)
            # `propagate_attributes` copies the trace-level attributes onto observations
            # started inside it, and also writes them onto the span that is current when it
            # is entered. That span is the request's server span, which goes to Tempo: user,
            # conversation and tenant would follow it there. So it is entered in an empty
            # context: no span is current, and no baggage of the request is copied onto the
            # observation either.
            no_span = otel_context.attach(otel_context.Context())
            try:
                with propagate_attributes(
                    trace_name=name, user_id=user_id, session_id=session_id, tags=tags or None
                ):
                    observation = self._client.start_observation(
                        trace_context={"trace_id": trace_id},
                        name=name,
                        as_type="span",
                        input=inputs or {},
                    )
            finally:
                otel_context.detach(no_span)
            return QueryTrace(observation, trace_id)
        except Exception as exc:
            # A trace is never worth a failed query.
            logger.warning("Langfuse trace not started: %s", exc)
            return QueryTrace()

    def flush(self) -> None:
        if self._client is not None:
            self._client.flush()

    def shutdown(self) -> None:
        """Send what is buffered and stop the threads of the client and of its provider."""
        if self._client is not None and self._provider is not None:
            try:
                self._client.shutdown()
            except Exception as exc:
                logger.warning("Langfuse shutdown failed: %s", exc)
            finally:
                self._provider.shutdown()
