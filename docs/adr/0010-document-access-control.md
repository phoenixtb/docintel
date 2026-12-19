# ADR-0010 — A document's access list is set at upload and travels with every chunk

- Status: accepted; in code
- Date: 2026-12-19

## Context

Three layers on the query side decide per chunk who may read it: a Qdrant filter on
`allowed_roles` / `allowed_users`, an OPA policy on classification, roles, users, department,
region and expiry, and the response cache's own classification and role fields. Nothing ever
supplied the values they check. Every chunk was stamped `internal` with empty lists, so the
layers enforced tenant membership and nothing else, and there was no way to upload a document
that only some members may read.

Two smaller facts shaped the model:

- The signed identity carries a coarse `role` (`tenant_user`, `tenant_admin`, `platform_admin`),
  a `clearance` derived from it, and a user id. It carries no department and no region.
- `allowed_roles` was compared with the caller's fine-grained permissions (`documents:rw`, …),
  which nobody would type into an access list.

## Decision

1. **Model.** A document has a `classification` (`public` < `internal` < `confidential` <
   `restricted`, default `internal`), `allowedRoles` (coarse role names) and `allowedUsers`
   (user ids, at most 50). A reader needs a clearance at or above the classification; if either
   list is non-empty the reader's role must be listed or the reader named. Department, region
   and expiry leave the model: no identity field feeds them.
2. **Set at upload, by a user, within their own reach.** The `acl` field of an upload is checked
   against the uploader's signed identity: a classification above their clearance is refused,
   and so is a list that would shut the uploader out. A service caller cannot set one. An
   upload without `acl` gets the default.
3. **Stored once, in document-service.** `documents.classification`, `allowed_roles`,
   `allowed_users` (V12) are the record. `documents.ready` carries the ACL and ingestion stamps
   it on every chunk; ingestion never invents one, and an ACL it cannot read fails the document.
4. **Content already stored keeps its ACL.** The document id is the content hash, so a second
   upload of the same bytes is the same document. Asking for another ACL is `409 ACL_CONFLICT`,
   never a silent success with the old one; an upload that names none is answered with the
   stored one. A FAILED or DELETING document started over keeps its ACL unless the upload names
   one and the stored ACL lets that uploader read the document: holding a document's bytes is
   no right to lower its classification.
5. **Every read path applies the same rule**, each where it can filter before returning
   anything: Qdrant payload filter in retrieval, with OPA as a second check; the cache keyed so
   an answer is only served to someone who could read every chunk behind it; document-service
   on list, detail and chunks.

## Consequences

- A tenant admin can keep a document from ordinary members, and a platform admin from tenant
  admins, by classification alone; lists narrow further.
- There is no call to edit an ACL. A reader of the document changes it by deleting the
  document and uploading it again with the new one (an upload over a document that is being
  deleted starts it over).
- **Rollout order: ingestion-service before document-service.** An ingestion worker from before
  this change ignores `acl` in the event and stamps the open default, so a confidential upload
  handled by it would get open chunks.
- Documents loaded by data-loader are `internal` and open: `files.available` carries no ACL.
- Role names are part of the contract; a new coarse role is a constraint change (V12) and a
  contract change.
- A caller without a clearance (a service acting for a tenant, a token with an unknown one)
  retrieves nothing. rag-service used to read such a caller as `internal`.
- A chunk ingested before ACLs existed has no ACL fields and is read as `internal` and open,
  in all three places that apply the rule.
- Department, region and expiry are gone from the chunk payload, its indexes, the policy and
  `UserContext`: nothing ever set them.

## Not covered

- Statistics are not by ACL: document and vector statistics count every document of the
  tenant. Deleting all documents removes them whatever their ACL and needs its own permission.
  A clean-up by filter is by ACL: it counts and deletes what its caller may read.
- The status stream filters by the identity a connection was opened with; a change of role or
  clearance takes effect when the connection is renewed, at most 15 minutes later.
- A follow-up question in a conversation is not cached: its answer is built from the asker's
  earlier turns as well, and an entry records only the chunks of the current one.
- A cache hit is not audited and not put to OPA; the rule is applied to the entry in rag-service.
- A cached answer is served within one role and clearance. A reader named individually on a
  document the first asker could not read gets that asker's answer, without the document, until
  the tenant's cache is invalidated. Nothing is disclosed; the answer is incomplete.
- Editing an ACL in place (needs a payload update of every chunk and a cache purge).
- ACLs on data-loader sources.
