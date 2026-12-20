# Contract — document access list (ACL)

Who may read a document beyond belonging to its tenant: how it is set, stored and carried.
Decision record: [ADR-0010](../adr/0010-document-access-control.md).

## Shape

The same object in the upload, the document responses and `documents.ready`:

```json
{"classification": "confidential", "allowedRoles": ["tenant_admin"], "allowedUsers": ["3312…"]}
```

| Field | Values | Default |
|---|---|---|
| `classification` | `public`, `internal`, `confidential`, `restricted` (ascending) | `internal` |
| `allowedRoles` | any of `tenant_user`, `tenant_admin`, `platform_admin` | `[]` |
| `allowedUsers` | user ids (`^[A-Za-z0-9_-]{1,64}$`), at most 50 | `[]` |

Lists are stored sorted and without duplicates. On the chunks the keys are snake case
(`classification`, `allowed_roles`, `allowed_users`; [vector-store.md](vector-store.md#point-payload)).

## Rule

A reader with clearance `c`, role `r` and user id `u` may read when

`c ≥ classification` **and** (`allowedRoles` and `allowedUsers` are both empty **or**
`r ∈ allowedRoles` **or** `u ∈ allowedUsers`).

Clearance comes from the role in the token (`tenant_user` → `internal`, `tenant_admin` →
`confidential`, `platform_admin` → `restricted`; `config/zitadel/actions-v2/main.py`). A caller
without a clearance, or with one that is not of the four, reads nothing by this rule; in
practice that is a service acting for a tenant, since the gateway signs `internal` for a user
token without the claim ([internal-auth.md](internal-auth.md)). A caller without a role or user
id matches no list.

On a chunk, an absent or null `classification` is `internal` and an absent or null list is
empty: chunks ingested before ACLs existed. Any other value the table above does not allow
(an unknown classification, a list that is not a list) is readable by nobody.

The rule exists once per language and once per engine that has to filter by it:

| Where | Form |
|---|---|
| document-service | `DocumentAcl.permits` (`.../domain/DocumentAcl.kt`) |
| Python services | `docintel_common.security.acl_permits` |
| Qdrant | `acl_filter` (`services/rag-service/src/components/retrieval.py`); exact for every ACL ingestion writes, possibly wider for a payload it never writes (a classification stored as a list, a list stored as a string), which the OPA decision after it denies |
| OPA | `docintel.chunk.allowed` (`config/opa/policies/docintel_chunk.rego`) |

## Setting it: `POST /api/v1/documents`

Optional multipart field `acl`, a JSON object of the shape above; every field optional. Without
the field the document is `internal` and open. With it, in this order:

| Check | Refusal |
|---|---|
| one JSON object with only the three fields, each at most once; known classification and roles; valid user ids, ≤ 50; no null in a list | 400 `ACL_INVALID` |
| the caller is a user (a service token carries no clearance) | 403 `ACL_REQUIRES_USER` |
| `classification` ≤ the uploader's clearance | 403 `CLASSIFICATION_ABOVE_CLEARANCE` |
| the rule above admits the uploader | 400 `ACL_EXCLUDES_UPLOADER` |

Nothing is stored for a refused upload. An unknown field is refused rather than ignored: a
misspelt `allowedRoles` must not become "open to everyone".

Same content again (the document id is the content hash):

| Stored document | Upload names | Result |
|---|---|---|
| any, and the uploader may not read the stored document | anything | 409 `ACL_CONFLICT`, without the document: holding its bytes is no right to its name, status or ACL. Nothing changes |
| PENDING, PROCESSING, COMPLETED | no ACL, or the stored one | 200, the stored document |
| PENDING, PROCESSING, COMPLETED | another ACL | 409 `ACL_CONFLICT`; the stored ACL is kept |
| FAILED, DELETING (started over) | none, or the stored one | 201, the ACL it had |
| FAILED, DELETING (started over) | another ACL, uploader may read the stored document | 201 with the new ACL |

There is no call to edit an ACL. `POST /internal/documents/from-path` and `files.available`
carry none: a new document from them is `internal` and open, one started over keeps its ACL.

## Carrying it

| Where | Form |
|---|---|
| `documents` row | `classification` (text, checked), `allowed_roles` (`text[]`, checked), `allowed_users` (`text[]`, at most 50), migration V12 |
| `documents.ready` | `acl` object ([events.md](events.md)) |
| every chunk in Qdrant | `meta.classification`, `meta.allowed_roles`, `meta.allowed_users`; upload metadata cannot replace them |

Deploy ingestion-service before document-service: a worker from before this field ignores it and
stamps the open default.

ingestion-service takes the ACL from the event only. An event without `acl` (queued before the
field existed) is `internal` and open; an `acl` that is not the documented object fails the
document (`FAILED`, entry in `documents.ready.dlq` with reason `unreadable acl: …`) and nothing
is ingested.

## Where it is enforced

| Read path | How |
|---|---|
| retrieval (rag-service) | the rule is part of the Qdrant query, so the candidates are the best chunks the caller may read. For a caller without clearance retrieval is skipped: no chunk is a candidate |
| before the answer (rag-service) | the retrieved chunks' ACLs go to OPA in one request (`POST /v1/data/docintel/chunk/allowed`, input `user` {`clearance`, `role`, `user_id`} and `chunks`; result: the indexes the caller may read). No decision (OPA down, error, policy not loaded, an index not asked about) fails the query with `ACCESS_CHECK_FAILED` ([query-errors.md](query-errors.md)) |
| response cache (rag-service) | an entry records the asker's role and clearance and the ACL of every chunk of the answer; it is served only to a caller of the same tenant, role and clearance whom the rule lets read every one of them. Entries from before these fields are never served. A question asked with conversation history is neither answered from the cache nor written to it: its answer also rests on the asker's earlier turns, which an entry does not describe. A cache hit is not put to OPA and writes no audit event |
| document list (`GET /api/v1/documents`) | the rule is a predicate of the query (`DocumentRepository.findReadable`): pages and `totalElements` are over readable documents only |
| detail with or without chunks, delete (`/api/v1/documents/{id}`); reprocess (`POST /api/v1/documents/{id}/reprocess`); chunks (`/internal/documents/{id}/chunks`, not routed by the gateway) | a document the caller may not read answers 404, as one that does not exist |
| status stream (`GET /api/v1/documents/events`) | the snapshot on connect and every `document_status` event go only to subscribers the document's ACL admits. A connection is filtered by the identity it was opened with and is ended by the service after `docintel.status-stream.max-age` (15 min, the access-token lifetime); the client reconnects and is checked again |
| clean-up (`POST /api/v1/documents/cleanup/preview`, `…/cleanup/jobs`) | the rule narrows the filter (`DocumentSpecifications.readableBy`): the preview counts, and a job deletes, only documents the caller who started it may read; each deletion checks the ACL again on the locked row |

Not by the ACL: `GET /api/v1/documents/stats` counts every document of the tenant, and
`DELETE /api/v1/documents/all` (permission `documents:delete_all`) removes them whatever their
ACL.

The sources of an answer carry a chunk's metadata without its three ACL fields.

`allowed_roles` is compared with the caller's coarse role (`X-User-Role` of the signed identity),
never with the permissions in `X-User-Roles`.

## Conformance

- The rule in Python: `lib/docintel-common/tests/test_security.py`. In OPA, same cases:
  `config/opa/tests/docintel_chunk_test.rego`.
- Qdrant filter, OPA as served, and Python agree on every pairing of 8 readers and 40 ACLs (retrieval dense and hybrid):
  rag-service `tests/test_document_acl.py`
  `test_retrieval_returns_exactly_the_chunks_the_rule_lets_the_reader_read`,
  `test_the_policy_opa_serves_keeps_exactly_the_chunks_the_rule_lets_the_reader_read` (real Qdrant,
  real OPA with `config/opa/policies`).
- Unreadable chunks do not use up the candidates:
  `test_unreadable_chunks_do_not_use_up_the_candidates`. No decision fails the check:
  `test_an_answer_that_is_not_a_decision_fails_the_check`,
  `test_an_opa_that_fails_or_cannot_be_reached_fails_the_check`.
- Cache: `test_an_answer_built_from_a_confidential_document_is_not_served_below_that_clearance`,
  `test_an_answer_built_from_a_document_that_names_a_user_is_not_served_to_another`,
  `test_an_answer_for_a_higher_clearance_is_not_served_even_when_built_from_open_documents`,
  `test_an_entry_written_before_the_acl_fields_is_never_served`;
  `test_a_turn_with_conversation_history_neither_reads_nor_writes_the_cache`.
- Malformed ACLs are denied whoever asks:
  `test_a_chunk_with_an_acl_the_contract_does_not_write_is_denied_whoever_asks`.
- document-service reads, every reader against every ACL with `DocumentAcl.permits` as the
  oracle: `DocumentAclReadTest` "the list holds exactly the documents the rule lets the reader
  read, and counts no others", "a document is found by id, with its chunks, only by a reader the
  rule admits", "a document the caller may not read is not deleted or reprocessed by them",
  "uploading the bytes of a document one may not read answers 409 without the document", "a
  failed document is not started over by an uploader its ACL shuts out", "status events and the
  snapshot on connect reach only readers of the document".
- End to end, two identities of one tenant: `tests/integration/run_acl_suite.py`.
- Rule and request checks: `DocumentAclTest` (document-service).
- Upload, storage, event, conflict, start-over: `DocumentAclUploadTest`.
- Event to chunks: ingestion `test_stream_worker.py`
  `test_the_acl_of_the_event_is_what_the_pipeline_stamps_on_the_chunks`,
  `test_an_event_from_before_the_acl_field_is_ingested_as_internal_and_open`,
  `test_an_acl_that_cannot_be_read_fails_the_document_and_ingests_nothing`; `test_chunk_meta.py`
  `test_the_acl_of_the_document_is_on_every_chunk_and_upload_metadata_cannot_widen_it`.
