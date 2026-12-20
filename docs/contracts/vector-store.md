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
| Payload indexes | `meta.document_id`, `meta.document_type`, `meta.classification`, `meta.allowed_roles`, `meta.allowed_users` (keyword) |
| Set at creation, not part of the contract | HNSW `m=16`, `ef_construct=100`; payload on disk; scalar `int8` quantization (quantile 0.99, kept in RAM) |

The vector names are those `qdrant-haystack` uses for a store with sparse embeddings; both
services read and write through it.

## Point payload

Each point carries its chunk's text and `meta`. Every chunk of a document gets the same keys
from three sources, the later winning (`chunk_meta` in `services/ingestion-service/src/pipeline.py`):

| Source | Keys |
|---|---|
| upload metadata (`metadata` of the upload or of `files.available`) | any key not listed below |
| the document and its run | `tenant_id`, `document_id`, `attempt_id`, `filename`, `domain`, `document_type` |
| the document's ACL ([document-acl.md](document-acl.md)) | `classification`, `allowed_roles`, `allowed_users` |

Per chunk, conversion sets `file_path`, `page_number`, `dl_meta` (which of them depends on the
converter), splitting and extraction set `split_id`, `split_idx_start`, `split_idx_end`,
`bert_token_count`, `page`, `extraction_path`, and `chunk_index`, the chunk's position in
the document (from 0), which rag-service reads for the citation label.

## Runs

A document is ingested in runs: one per start (upload, reprocess), named by the `attemptId`
of [`documents.ready`](events.md). What a run writes is its own.

| Item | Value |
|---|---|
| Chunk id | UUID from the first 16 bytes of `sha256("{document_id}:{attempt_id}:{chunk_index}")`; the id of the chunk row in document-service and of the Haystack document, from which `qdrant-haystack` derives the point id |
| `meta.attempt_id` | the run that wrote the point; absent on points written before runs were recorded |

| Rule | Why | Proved by |
|---|---|---|
| The same run delivered again overwrites its own points (as far as extraction gives the same chunks again); two runs of a document, and two documents with the same text, never write the same point. | Before, ids were content hashes: a re-ingest with another domain left the earlier points beside the new ones, and on the sharded PDF path two documents with an identical page shared one point, which the later ingest took over and whose deletion removed it from the other. | ingestion-service `tests/test_run_points.py` "test_a_run_delivered_twice_overwrites_its_own_points", "test_two_runs_of_a_document_and_two_documents_with_the_same_text_never_share_a_point"; `tests/test_pipeline_runs.py` |
| A run starts and continues only while document-service says the document waits for it ([chunk writes](document-lifecycle.md#chunk-writes-belong-to-a-run)): asked before the file is fetched, at every chunk write, and after the last write. A run that is refused removes the points with its `attempt_id`, acknowledges its entry and reports nothing. An entry given up on after its last delivery does the same check and removal first. | A reprocess, a new upload or a delete leaves the earlier run's entry in the stream, or the run in progress. Deleting by its own `attempt_id` is safe at any time: no other run writes points with it. | `tests/test_stream_worker.py` "test_a_run_the_document_no_longer_waits_for_is_not_started", "test_a_run_refused_at_a_chunk_write_removes_its_points_and_reports_nothing", "test_a_run_superseded_after_its_last_write_deletes_only_its_own_points", "test_a_superseded_run_removes_its_points_even_when_another_instance_took_its_entry", "test_an_entry_given_up_on_removes_the_points_of_its_run_only_if_the_run_was_superseded"; `tests/test_run_points.py` "test_a_superseded_run_removes_its_own_points_and_no_others" |
| A run that finishes removes the document's points it did not write: those of other runs and those without a run. It lists their ids, then asks whether it is still the document's run, then deletes the listed ids. | Every listed point existed before a moment at which this run was the current one, so none belongs to a newer run. Deleting by filter ("not this run") after the answer would also remove the points a newer run wrote in between. | `tests/test_stream_worker.py` "test_a_finished_run_lists_the_other_points_then_confirms_it_is_current_then_deletes_them"; `tests/test_run_points.py` "test_the_points_a_run_did_not_write_are_those_of_other_runs_of_its_document_and_of_before_runs", "test_ids_listed_before_a_newer_run_wrote_do_not_touch_that_runs_points" |
| If that removal fails the document is still `COMPLETED`; the points stay until the document is ingested again or deleted. | The run's own chunks and points are complete; failing it would re-ingest the whole document for a clean-up. | `tests/test_stream_worker.py` "test_a_failure_while_removing_earlier_points_does_not_fail_the_finished_document" |

Not covered:

- While a completed document is re-ingested, the points of the earlier run and those the new
  run has written so far are both retrievable.
- A run killed between a refused write and its clean-up leaves its points until its entry is
  delivered again (after 120 s) or given up on; if that last check fails too, they stay.
- Two deliveries of one run at work at the same time (the stale-document sweep queued a run
  that was silent in a long shard) write the same ids. Where extraction is not repeatable
  (VLM pages) the chunks and points of a position can come from different deliveries, and the
  delivery with more chunks leaves the extra ones. Nothing of the run is removed for that:
  removing a run's own points by count could remove what the other delivery still relies on.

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
dense vector of the embedding dimension, `Cosine`, payload indexes `tenant_id`, `reader_role` and
`reader_clearance` (who may be served an entry: [document-acl.md](document-acl.md#where-it-is-enforced)),
and `searched_type` (the document type the question named, or `all`: an answer is served only to
a question about the same; entries without it never are).
rag-service creates it at startup, adds the indexes it lacks and
replaces one of another vector size (`TestResponseCacheCollection`); it holds nothing that
cannot be computed again. admin-service counts and deletes its points and never creates or
drops it (`CacheServiceTest`).
