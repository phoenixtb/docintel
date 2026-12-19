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
without a clearance reads nothing by this rule. Implemented in
`services/document-service/.../domain/DocumentAcl.kt` (`permits`).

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
| PENDING, PROCESSING, COMPLETED | no ACL, or the stored one | 200, the stored document |
| PENDING, PROCESSING, COMPLETED | another ACL | 409 `ACL_CONFLICT`; the stored ACL is kept |
| FAILED, DELETING (started over) | none, or the stored one | 201, the ACL it had |
| FAILED, DELETING (started over) | another ACL, uploader may read the stored document | 201 with the new ACL |
| FAILED, DELETING (started over) | another ACL, uploader may not | 409 `ACL_CONFLICT`; nothing changes |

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

| Read path | State |
|---|---|
| retrieval and answer (rag-service) | classification by the OPA chunk check and the cache; role and user lists not yet by this rule (they are compared with permissions) |
| document list, detail, chunks (document-service) | not yet |

## Conformance

- Rule and request checks: `DocumentAclTest` (document-service).
- Upload, storage, event, conflict, start-over: `DocumentAclUploadTest`.
- Event to chunks: ingestion `test_stream_worker.py`
  `test_the_acl_of_the_event_is_what_the_pipeline_stamps_on_the_chunks`,
  `test_an_event_from_before_the_acl_field_is_ingested_as_internal_and_open`,
  `test_an_acl_that_cannot_be_read_fails_the_document_and_ingests_nothing`; `test_chunk_meta.py`
  `test_the_acl_of_the_document_is_on_every_chunk_and_upload_metadata_cannot_widen_it`.
