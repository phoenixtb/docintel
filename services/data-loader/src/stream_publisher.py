"""
Thin async Redis Streams publisher for the data-loader service.

data-loader only PRODUCES to files.available — it does not consume any streams.
Keeping the implementation local avoids pulling in the ML-heavy docintel-common
library (torch, transformers) into a lightweight data-loader container.
"""

import json
import logging
from collections.abc import Callable
from datetime import datetime, timezone

from docintel_common.messaging import DEFAULT_MAXLEN, envelope_fields, new_traceparent, stream_client

logger = logging.getLogger(__name__)

TOPIC_FILES_AVAILABLE = "files.available"
_DOCUMENT_SERVICE_GROUP = "document-service"


class StreamPublisher:
    """Async publisher for the files.available Redis Stream."""

    def __init__(
        self,
        host: str,
        port: int,
        password: str | None = None,
        clock: Callable[[], datetime] | None = None,
    ) -> None:
        self._clock = clock or (lambda: datetime.now(timezone.utc))
        # It never reads with a wait, so it need not allow for one: with a silent Redis every
        # attempt of every file takes this long.
        self._redis = stream_client(host, port, password, socket_timeout_s=5.0)

    async def ensure_consumer_group(self) -> None:
        """
        Create the stream and the document-service consumer group if absent.
        Called once at startup; safe to call repeatedly (idempotent).
        """
        try:
            await self._redis.xgroup_create(
                name=TOPIC_FILES_AVAILABLE,
                groupname=_DOCUMENT_SERVICE_GROUP,
                id="$",
                mkstream=True,
            )
            logger.info(
                "Created consumer group '%s' on stream '%s'",
                _DOCUMENT_SERVICE_GROUP, TOPIC_FILES_AVAILABLE,
            )
        except Exception as e:
            if "BUSYGROUP" in str(e):
                pass  # already exists — idempotent
            else:
                logger.warning(
                    "Could not create consumer group on '%s': %s", TOPIC_FILES_AVAILABLE, e
                )

    async def publish_file_available(self, payload: dict) -> str:
        """
        Publish a files.available event.

        Payload keys mirror FilesAvailableEvent (camelCase, matching Jackson
        defaults in the Kotlin document-service consumer):
          objectPath, contentHash, tenantId, filename, contentType,
          fileSize, dataSourceId, domainHint, metadata
        """
        # The pipeline starts here: a new event id and a new trace for every file, named
        # explicitly. A load publishes up to a million files from one request; under the
        # request's span they would all be one trace, larger than a trace store accepts.
        fields = envelope_fields(self._clock(), traceparent=new_traceparent())
        fields["payload"] = json.dumps(payload)
        msg_id: str = await self._redis.xadd(
            TOPIC_FILES_AVAILABLE,
            fields,
            # Bounded like every pipeline stream; the consumer handles an entry in milliseconds.
            maxlen=DEFAULT_MAXLEN[TOPIC_FILES_AVAILABLE],
            approximate=True,
        )
        logger.debug(
            "Published files.available: file=%s tenant=%s id=%s trace=%s",
            payload.get("filename"), payload.get("tenantId"), msg_id, fields["traceparent"][3:35],
        )
        return msg_id

    async def close(self) -> None:
        await self._redis.aclose()
