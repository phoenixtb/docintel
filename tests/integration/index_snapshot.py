"""
The tenant's chunks as the index holds them, read once per retrieval check.

Sources in an answer carry the first 600 characters of a chunk; evidence is judged on the
whole chunk, and parse checks on all chunks of a document, so the harness reads them from
Qdrant directly: a scroll of the tenant's collection, payload only, no writes.

Qdrant listens on 127.0.0.1:6333 (compose). The API key comes from QDRANT_API_KEY or the
repository's .env, the file the stack itself reads; it is never printed.
"""

from __future__ import annotations

import os
from pathlib import Path

import httpx

from evidence import Chunk

ROOT = Path(__file__).resolve().parents[2]
COLLECTION_PREFIX = "documents_"  # docintel_common.vector_store.TENANT_COLLECTION_PREFIX
PAGE = 256


def _setting(name: str, default: str | None = None) -> str | None:
    if os.environ.get(name):
        return os.environ[name]
    env = ROOT / ".env"
    if env.exists():
        for line in env.read_text().splitlines():
            key, _, value = line.partition("=")
            if key.strip() == name:
                return value.strip().strip("'\"")
    return default


def chunk_of(point: dict) -> Chunk:
    payload = point.get("payload") or {}
    meta = payload.get("meta") or {}
    order = meta.get("chunk_index", meta.get("split_id", 0))
    return Chunk(
        id=str(payload.get("id") or point.get("id")),
        document_id=str(meta.get("document_id") or ""),
        filename=str(meta.get("filename") or ""),
        order=int(order) if order is not None else 0,
        page=meta.get("page"),
        extraction_path=meta.get("extraction_path"),
        content=payload.get("content") or "",
    )


def read(tenant_id: str, url: str | None = None, timeout: float = 30.0,
         transport: httpx.BaseTransport | None = None) -> list[Chunk]:
    """Every chunk of the tenant. Raises when the index cannot be read: evidence needs it."""
    base = (url or _setting("QDRANT_HOST_URL", "http://localhost:6333")).rstrip("/")
    key = _setting("QDRANT_API_KEY")
    headers = {"api-key": key} if key else {}
    collection = f"{COLLECTION_PREFIX}{tenant_id}"
    chunks: list[Chunk] = []
    offset = None
    with httpx.Client(base_url=base, headers=headers, timeout=timeout, transport=transport) as client:
        while True:
            body = {"limit": PAGE, "with_payload": True, "with_vector": False}
            if offset is not None:
                body["offset"] = offset
            resp = client.post(f"/collections/{collection}/points/scroll", json=body)
            if resp.status_code != 200:
                raise RuntimeError(f"could not read collection {collection}: HTTP {resp.status_code}")
            result = resp.json()["result"]
            chunks += [chunk_of(p) for p in result["points"]]
            offset = result.get("next_page_offset")
            if offset is None:
                return chunks
