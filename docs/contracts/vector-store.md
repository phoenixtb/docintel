# Contract — vector store

A tenant's chunks are points in one Qdrant collection. ingestion-service writes it,
rag-service queries it, admin-service deletes it with the tenant. They agree on the schema
below ([ADR-0008](../adr/0008-one-vector-schema-one-creator.md)). In code it exists once:
`docintel_common.vector_store`.

## Tenant collection

| Item | Value |
|---|---|
| Name | `documents_{tenantId}` |
| Dense vector | named `text-dense`; size = the embedding model's dimension (`LLM_EMBED_DIM` in ingestion-service, `QDRANT_EMBEDDING_DIM` in rag-service; 1024); distance `Cosine` |
| Sparse vector | named `text-sparse`; modifier `idf` |
| Payload indexes | `meta.document_id`, `meta.document_type`, `meta.classification`, `meta.allowed_roles`, `meta.allowed_users`, `meta.department`, `meta.region` (keyword); `meta.expires_at` (datetime) |
| Set at creation, not part of the contract | HNSW `m=16`, `ef_construct=100`; payload on disk; scalar `int8` quantization (quantile 0.99, kept in RAM) |

The vector names are those `qdrant-haystack` uses for a store with sparse embeddings; both
services read and write through it.

## Point payload

Each point carries its chunk's text and `meta`. Every chunk of a document gets the same keys
from three sources, the later winning (`chunk_meta` in `services/ingestion-service/src/pipeline.py`):

| Source | Keys |
|---|---|
| upload metadata (`metadata` of the upload or of `files.available`) | any key not listed below |
| the document | `tenant_id`, `document_id`, `filename`, `domain`, `document_type` |
| the document's ACL | `classification`, `allowed_roles`, `allowed_users`, `department`, `region`, `expires_at` |

Per chunk, conversion sets `file_path`, `page_number`, `dl_meta` (which of them depends on the
converter), splitting and extraction set `split_id`, `split_idx_start`, `split_idx_end`,
`bert_token_count`, `page`, `extraction_path`; rag-service reads `chunk_index`.

## Who does what

| Service | May | Must not |
|---|---|---|
| ingestion-service | create the collection on a tenant's first ingestion (`ensure_tenant_collection`); add a missing payload index; write and delete points; delete the collection | write to a collection that does not conform |
| rag-service | query a conforming collection (`verify_tenant_collection`) | create a collection; query one that does not conform |
| admin-service | delete the collection with the tenant | create it |
| operator | re-create a non-conforming collection (`python -m src.tools.vector_schema` in ingestion-service) | |

## Rules

| Rule | Why | Proved by |
|---|---|---|
| A collection is conforming when the two vector names, the dense size and distance, and the sparse modifier are as above. Nothing else is compared. | These are what a reader and a writer must share; index and storage tuning can change on a live collection without breaking either. | `test_a_created_collection_has_the_contract_schema`, `test_another_size_or_distance_is_refused`, `test_every_difference_is_listed` |
| A collection without the IDF modifier is refused by writer and reader, and left as it is. | Qdrant answers a sparse query against it with term frequency instead of BM25: nothing fails, ranking gets worse. Repairing it means dropping the tenant's vectors, an operator's decision. | `test_a_collection_without_the_idf_modifier_is_refused_by_both_and_left_alone`; rag-service `TestTenantCollectionIsOnlyRead::test_a_collection_without_the_idf_modifier_is_refused` |
| A missing collection means the tenant has no documents, also when it was deleted after rag-service had opened it. A query returns none and creates nothing. | Only the writer knows the schema it will write. | `test_verifying_a_missing_collection_reports_it_and_creates_nothing`; `TestTenantCollectionIsOnlyRead::test_a_tenant_without_a_collection_has_no_documents_and_gets_no_collection`, `::test_the_first_query_after_the_first_ingestion_finds_the_document`, `::test_a_collection_deleted_after_a_query_means_no_documents_until_it_is_created_again` |
| Deleting a document's points is not subject to the schema check and creates no collection. | Removing points is harmless whatever the schema, and a delete that failed would leave the document `DELETING`. | ingestion-service `test_deleting_a_document_goes_through_the_plain_client_and_never_opens_a_store`, `test_deleting_a_document_of_a_tenant_without_a_collection_creates_none` |
| Creating is idempotent and keeps existing points; a missing payload index is added to a conforming collection. | Two workers may meet a new tenant at once; an index can be added to the contract later. | `test_ensuring_twice_changes_nothing_and_keeps_the_points`, `test_losing_the_race_to_create_is_not_an_error`, `test_missing_indexes_are_added_to_a_conforming_collection` |
| Upload metadata adds keys to `meta` and replaces none of those listed under [Point payload](#point-payload); such a key is dropped, and logged by name at WARNING unless it repeats the value set anyway. | The uploader chooses the metadata. A `document_id` of another document would leave chunks that survive this document's deletion and are cited as the other; `classification` or `allowed_roles` would widen who retrieves them. The domain is the uploader's to choose, through the upload's `domain`, not through metadata that would disagree with the document row. | ingestion-service `tests/test_chunk_meta.py` |
| A document whose tenant collection is refused ends `FAILED` at once with `Vector collection schema mismatch: <differences>`; it is not retried and not dead-lettered. | A redelivery finds the collection unchanged, and so does every other document of the tenant. | `test_a_collection_with_another_schema_fails_the_document_at_once_with_the_reason` |

## Response cache

`response_cache` belongs to rag-service alone and is not part of this contract: one unnamed
dense vector of the embedding dimension, `Cosine`, payload indexes `tenant_id` and
`max_classification_level`. rag-service creates it at startup, adds the indexes it lacks and
replaces one of another vector size (`TestResponseCacheCollection`); it holds nothing that
cannot be computed again. admin-service counts and deletes its points and never creates or
drops it (`CacheServiceTest`).
