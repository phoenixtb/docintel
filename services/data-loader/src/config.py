"""Data loader service configuration."""

from functools import lru_cache

from pydantic import Field
from pydantic_settings import BaseSettings


class Settings(BaseSettings):
    # Object storage is configured by OBJECT_STORE_* and read by
    # docintel_common.object_store.ObjectStoreConfig.from_env().

    # --- Document service ---
    document_service_url: str = Field(
        default="http://document-service:8081",
        alias="DOCUMENT_SERVICE_URL",
    )

    # --- Internal auth ---
    # The services this one accepts calls from and their public keys:
    # `issuer=key[,key];issuer=key` (base64 SPKI DER, EC P-256). Empty: no service may call.
    internal_service_public_keys: str = Field(default="", alias="INTERNAL_SERVICE_PUBLIC_KEYS")
    # This service's own key, base64 PKCS#8 DER (EC P-256): signs its calls to document-service.
    internal_service_private_key: str = Field(default="", alias="INTERNAL_SERVICE_PRIVATE_KEY")
    # Public keys the gateway's X-Internal-Identity token is verified with: comma-separated
    # base64 SPKI DER, EC P-256. Required; the service does not start without a usable key.
    internal_identity_public_keys: str = Field(default="", alias="INTERNAL_IDENTITY_PUBLIC_KEYS")

    # --- Redis Streams ---
    redis_host: str = Field(default="redis", alias="REDIS_HOST")
    redis_port: int = Field(default=6379, alias="REDIS_PORT")
    redis_password: str | None = Field(default=None, alias="REDIS_PASSWORD")

    model_config = {"env_file": ".env", "extra": "ignore"}


@lru_cache(maxsize=1)
def get_settings() -> Settings:
    return Settings()
