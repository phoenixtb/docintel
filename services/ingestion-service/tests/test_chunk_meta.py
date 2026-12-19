"""What ends up on every chunk: upload metadata adds keys and replaces none the pipeline owns."""

import logging

import pytest
from docintel_common.security import Classification, DocumentACL
from haystack.dataclasses import Document

from src import pipeline
from src.pipeline import ChunkIdentity, MetadataEnricher, chunk_id, chunk_meta


def _meta(extra: dict | None, acl: DocumentACL | None = None) -> dict:
    return chunk_meta(
        tenant_id="acme", document_id="doc-1", attempt_id="run-1", filename="policy.pdf",
        domain="hr_policy", acl=acl or DocumentACL(), extra_meta=extra,
    )


def test_system_and_acl_keys_are_set_without_upload_metadata() -> None:
    assert _meta(None) == {
        "tenant_id": "acme", "document_id": "doc-1", "attempt_id": "run-1", "filename": "policy.pdf",
        "domain": "hr_policy", "document_type": "hr_policy",
        "classification": "internal", "allowed_roles": [], "allowed_users": [],
        "department": None, "region": "global", "expires_at": None,
    }


def test_upload_metadata_adds_its_own_keys() -> None:
    meta = _meta({"author": "J. Doe", "domain_hint": "hr_policy"})

    assert (meta["author"], meta["domain_hint"]) == ("J. Doe", "hr_policy")


@pytest.mark.parametrize(
    ("key", "value", "kept"),
    [
        ("document_id", "someone-elses-doc", "doc-1"),
        ("tenant_id", "globex", "acme"),
        ("attempt_id", "another-run", "run-1"),
        ("filename", "other.pdf", "policy.pdf"),
        ("domain", "contracts", "hr_policy"),
        ("document_type", "contracts", "hr_policy"),
        ("classification", "public", "confidential"),
        ("allowed_roles", ["everyone"], ["hr"]),
        ("allowed_users", ["mallory"], []),
        ("department", "sales", None),
        ("region", "eu", "global"),
        ("expires_at", "2999-01-01T00:00:00Z", None),
    ],
)
def test_upload_metadata_cannot_replace_a_system_or_acl_key(key: str, value: object, kept: object) -> None:
    acl = DocumentACL(classification=Classification.CONFIDENTIAL, allowed_roles=["hr"])

    assert _meta({key: value}, acl)[key] == kept


def test_upload_metadata_cannot_replace_what_the_splitter_and_extractors_set() -> None:
    # The enricher merges this dict over each chunk's own metadata.
    chunk = Document(content="text", meta={"split_id": 7, "split_idx_start": 120, "page": 3})

    MetadataEnricher().run(
        documents=[chunk],
        meta_override=_meta({"split_id": 0, "split_idx_start": 0, "page": 99, "extraction_path": "vlm",
                             "split_idx_end": 1, "bert_token_count": 1, "chunk_index": 5,
                             "file_path": "/etc/passwd", "page_number": 1, "dl_meta": {},
                             "note": "kept"}),
    )

    assert (chunk.meta["split_id"], chunk.meta["split_idx_start"], chunk.meta["page"]) == (7, 120, 3)
    assert not {"extraction_path", "chunk_index", "file_path", "page_number", "dl_meta"} & chunk.meta.keys()
    assert chunk.meta["note"] == "kept"


def test_dropped_keys_are_logged_by_name_without_their_values(caplog: pytest.LogCaptureFixture) -> None:
    with caplog.at_level(logging.WARNING, logger="src.pipeline"):
        _meta({"document_id": "s3cret-value", "tenant_id": "globex", "author": "J. Doe"})

    (record,) = caplog.records
    assert "['document_id', 'tenant_id']" in record.getMessage()
    assert "s3cret-value" not in record.getMessage() and "globex" not in record.getMessage()


def test_a_reserved_key_repeating_the_value_set_anyway_is_not_logged(caplog: pytest.LogCaptureFixture) -> None:
    # data-loader sends the tenant and the domain it also passes as the hint.
    with caplog.at_level(logging.WARNING, logger="src.pipeline"):
        meta = _meta({"tenant_id": "acme", "domain": "hr_policy", "source": "sample_dataset"})

    assert caplog.records == []
    assert (meta["tenant_id"], meta["domain"], meta["source"]) == ("acme", "hr_policy", "sample_dataset")


def test_nothing_is_logged_when_no_key_is_reserved(caplog: pytest.LogCaptureFixture) -> None:
    with caplog.at_level(logging.WARNING, logger="src.pipeline"):
        _meta({"author": "J. Doe"})

    assert caplog.records == []


class _Conversion:
    def run(self, _inputs: dict) -> dict:
        return {"joiner": {"documents": [Document(content="some text", meta={"file_path": "/tmp/x.txt"})]}}


class _Ingestion:
    """Stands in for the Haystack pipeline: the enricher for real, nothing embedded or written."""

    def run(self, inputs: dict, include_outputs_from: set[str]) -> dict:
        enriched = MetadataEnricher().run(**inputs["enricher"])["documents"]
        enriched = ChunkIdentity().run(documents=enriched, **inputs["identity"])["documents"]
        return {"writer": {"documents_written": len(enriched)}, "embedder": {"documents": enriched}}


def test_the_text_path_writes_chunks_with_the_documents_own_keys(monkeypatch: pytest.MonkeyPatch, tmp_path) -> None:
    monkeypatch.setattr(pipeline, "_get_conversion_pipeline", lambda cfg: _Conversion())
    monkeypatch.setattr(pipeline, "_get_ingestion_pipeline", lambda tenant_id, cfg: _Ingestion())
    source = tmp_path / "notes.txt"
    source.write_text("some text")

    result = pipeline.run_ingestion(
        file_paths=[source], document_id="doc-1", tenant_id="acme", filename="notes.txt",
        domain_hint="hr_policy",
        extra_meta={"document_id": "other", "tenant_id": "globex", "domain": "contracts", "attempt_id": "other-run",
                    "chunk_index": 9, "allowed_roles": ["everyone"], "file_path": "/etc/passwd", "author": "J. Doe"},
        attempt_id="run-1",
    )

    (chunk,) = result["chunks"]
    meta = chunk["metadata"]
    assert (meta["document_id"], meta["tenant_id"], meta["domain"], meta["document_type"]) == (
        "doc-1", "acme", "hr_policy", "hr_policy")
    assert (meta["allowed_roles"], meta["file_path"], meta["author"]) == ([], "/tmp/x.txt", "J. Doe")
    assert (meta["attempt_id"], meta["chunk_index"]) == ("run-1", 0)
    assert chunk["chunk_id"] == chunk_id("doc-1", "run-1", 0)


def test_the_acl_of_the_document_is_on_every_chunk_and_upload_metadata_cannot_widen_it() -> None:
    acl = DocumentACL(
        classification=Classification.CONFIDENTIAL, allowed_roles=["tenant_admin"], allowed_users=["u-2"],
    )

    meta = _meta({"classification": "public", "allowed_roles": [], "allowed_users": ["u-9"]}, acl)

    assert meta["classification"] == "confidential"
    assert meta["allowed_roles"] == ["tenant_admin"]
    assert meta["allowed_users"] == ["u-2"]
