# ADR-0008 — One vector schema, created by ingestion-service, checked by every opener

- Status: accepted
- Date: 2026-12-19

## Context

Three services created a tenant's Qdrant collection, each with its own schema, and whichever
met a new tenant first decided it.

| Creator | When | Dense | Sparse |
|---|---|---|---|
| admin-service `ProvisioningService` | tenant creation | unnamed, 768 | `sparse`, no IDF |
| rag-service `create_document_store` (Haystack creates a missing collection) | first query | `text-dense`, 1024 | `text-sparse`, no IDF |
| ingestion-service `get_document_store` | first ingestion | `text-dense`, 1024 | `text-sparse`, IDF |

Haystack's own check of an existing collection (`qdrant-haystack` 10.3) compares distance,
size and named-versus-unnamed vectors only. A collection without the IDF modifier passes it,
and Qdrant then answers sparse queries with term frequency instead of BM25. Nothing failed:
hybrid retrieval was worse for every tenant that was queried, or created through the admin
API with a matching size, before its first upload.

## Decision

1. **The schema is a contract** ([vector-store.md](../contracts/vector-store.md)) and exists
   in code once, `docintel_common.vector_store`.
2. **ingestion-service is the only creator.** It creates the collection on a tenant's first
   ingestion (`ensure_tenant_collection`), before Haystack opens it.
3. **rag-service only verifies** (`verify_tenant_collection`). A missing collection is a
   tenant without documents: the query returns none and creates nothing.
4. **admin-service creates nothing in Qdrant**; it still deletes the collection with the tenant.
5. **A non-conforming collection is refused, never repaired in place.** The writer fails the
   document terminally with the differences; the reader raises. Re-creating it is an
   operator's command (`python -m src.tools.vector_schema recreate <tenant> --yes`), after
   which the tenant's documents are reprocessed.
6. **Compared:** vector names, dense size and distance, sparse modifier. **Not compared:**
   HNSW, quantization, on-disk settings (tunable on a live collection). **Added when
   missing:** payload indexes.
7. **`response_cache` is rag-service's own**, sized from its configuration, replaced when the
   size differs.

## Why not

| Alternative | Why not |
|---|---|
| admin-service creates the collection at tenant creation | a second implementation of the schema in Kotlin, to be kept equal to the one Haystack writes through; and a tenant created before this decision would still need the first writer to check |
| rag-service creates it when missing, with the right schema | two creators again; a query for a mistyped or deleted tenant would leave an empty collection behind |
| Repair in place (set the modifier on the existing collection) | Qdrant does not let the modifier of an existing sparse vector be changed; the points have to be written again |
| Re-create automatically on mismatch | deletes a tenant's vectors as a side effect of an upload or a query |
| Compare the whole configuration | an operator tuning HNSW or quantization on a live collection would take ingestion and retrieval down |
| Dead-letter documents refused for the schema | every document of the tenant would be dead-lettered for one cause; the document's `FAILED` reason and the ERROR log name it |

## Consequences

- A tenant has no collection until its first ingestion; rag-service treats that as "no documents".
- A collection created before this decision by admin-service or rag-service is refused. An
  operator runs `check`, re-creates what it lists, and reprocesses those tenants' documents.
- The OpenTofu `infra` stack, which created a shared `documents` collection nobody used and
  `response_cache`, was removed after this decision: no collection is created outside the
  service that owns it.
- rag-service's `QDRANT_QUANTIZATION` setting is gone: it only ever applied to a collection
  rag-service created.
