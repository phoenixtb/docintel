"""
Circuit breaker for one outbound dependency.

Why: a dependency that is down or slow costs every request its full timeout.
After `failure_threshold` consecutive failures the breaker opens and callers
skip the call for `open_seconds`; then one caller at a time is let through as
a probe. A probe that succeeds closes the breaker, one that fails opens it
for another period.

The component is called from the executor's worker threads, so every state
change happens under a lock. The clock is injected (monotonic seconds).
"""

import logging
import threading
import time
from collections.abc import Callable

logger = logging.getLogger(__name__)

CALL = "call"  # admitted while closed
PROBE = "probe"  # the one call admitted after an open period


class CircuitBreaker:
    def __init__(
        self,
        name: str,
        *,
        failure_threshold: int,
        open_seconds: float,
        monotonic: Callable[[], float] = time.monotonic,
    ):
        if failure_threshold < 1:
            raise ValueError("failure_threshold must be at least 1")
        if open_seconds <= 0:
            raise ValueError("open_seconds must be positive")
        self._name = name
        self._failure_threshold = failure_threshold
        self._open_seconds = open_seconds
        self._monotonic = monotonic
        self._lock = threading.Lock()
        self._consecutive_failures = 0
        self._open_until: float | None = None  # None = closed
        self._probe_in_flight = False

    def allow(self) -> str | None:
        """A permit if the caller may make the call, else None. Every permit
        must be handed back once, to record_success() or record_failure()."""
        with self._lock:
            if self._open_until is None:
                return CALL
            if self._monotonic() < self._open_until or self._probe_in_flight:
                return None
            self._probe_in_flight = True
            return PROBE

    def record_success(self, permit: str) -> None:
        with self._lock:
            if permit == PROBE:
                logger.warning("Circuit breaker %s closed: the probe call succeeded", self._name)
                self._consecutive_failures = 0
                self._open_until = None
                self._probe_in_flight = False
            elif self._open_until is None:
                self._consecutive_failures = 0
            # A call admitted before the breaker opened that succeeds afterwards
            # changes nothing: the probe decides when to close.

    def record_failure(self, permit: str) -> None:
        with self._lock:
            if permit == PROBE:
                self._probe_in_flight = False
                self._open_until = self._monotonic() + self._open_seconds
                logger.warning(
                    "Circuit breaker %s stays open for %.0f s: the probe call failed",
                    self._name,
                    self._open_seconds,
                )
                return
            self._consecutive_failures += 1
            # Calls admitted before it opened may still fail afterwards; they
            # neither extend the open period nor release the probe slot.
            if self._open_until is None and self._consecutive_failures >= self._failure_threshold:
                self._open_until = self._monotonic() + self._open_seconds
                logger.warning(
                    "Circuit breaker %s opened for %.0f s after %d consecutive failures",
                    self._name,
                    self._open_seconds,
                    self._consecutive_failures,
                )
