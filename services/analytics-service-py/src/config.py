from functools import lru_cache
from pydantic import Field
from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    model_config = SettingsConfigDict(
        env_file=".env",
        env_file_encoding="utf-8",
        extra="ignore",
        case_sensitive=False,
    )

    clickhouse_host: str = "clickhouse"
    clickhouse_port: int = 8123
    clickhouse_user: str = "clickhouse"
    clickhouse_password: str = "clickhouse"
    clickhouse_database: str = "docintel_analytics"
    # How long ClickHouse keeps what users typed and were answered (questions, answers,
    # sources, feedback comments), and the events themselves. Applied at startup. Bounded
    # above because `created_at + interval` past 2106 wraps into the past in a DateTime and
    # would expire everything at once.
    analytics_text_retention_days: int = Field(default=90, ge=1, le=3650)
    analytics_row_retention_months: int = Field(default=13, ge=1, le=120)
    # Seconds between attempts to create the schema and set the retention when ClickHouse
    # refused at startup.
    analytics_schema_retry_interval_s: float = Field(default=60.0, gt=0)

    service_version: str = "0.1.0"

    # The services this one accepts calls from and their public keys:
    # `issuer=key[,key];issuer=key` (base64 SPKI DER, EC P-256). Empty: no service may call.
    internal_service_public_keys: str = ""
    # Public keys the gateway's X-Internal-Identity token is verified with: comma-separated
    # base64 SPKI DER, EC P-256. Required; the service does not start without a usable key.
    internal_identity_public_keys: str = ""

    # ── Redis Streams consumer (A7 — query telemetry) ──────────────────────────
    redis_host: str = "redis"
    redis_port: int = 6379
    redis_password: str | None = None
    # Flush to ClickHouse every N buffered events or T seconds, whichever first.
    analytics_consumer_batch_size: int = 200
    analytics_consumer_flush_interval_s: float = 5.0
    # XAUTOCLAIM idle threshold — a worker that crashed mid-batch (after
    # XREADGROUP, before ack) leaves messages in the PEL; reclaim after this.
    analytics_consumer_claim_idle_ms: int = 300_000

    # ── B4 — Langfuse trace deep-links ─────────────────────────────────────────
    # Browser-reachable Langfuse URL (distinct from any internal service DNS
    # name) used to build clickable trace links in the Insights UI.
    langfuse_public_host: str = "http://localhost:3000"


@lru_cache
def get_settings() -> Settings:
    return Settings()
