package docintel_chunk_test

import rego.v1

import data.docintel.chunk

# The read rule of docs/contracts/document-acl.md as OPA decides it for a batch of chunks.
# The same cases as lib/docintel-common tests/test_security.py (acl_permits).

user(clearance, role, id) := {"clearance": clearance, "role": role, "user_id": id}

acl(classification, roles, users) := {
	"classification": classification,
	"allowed_roles": roles,
	"allowed_users": users,
}

allowed(u, chunks) := result if {
	result := chunk.allowed with input as {"user": u, "chunks": chunks}
}

levels := ["public", "internal", "confidential", "restricted"]

every_level := [acl(level, [], []) | some level in levels]

test_a_clearance_reads_its_own_classification_and_those_below if {
	allowed(user("public", "tenant_user", "u1"), every_level) == {0}
	allowed(user("internal", "tenant_user", "u1"), every_level) == {0, 1}
	allowed(user("confidential", "tenant_admin", "u1"), every_level) == {0, 1, 2}
	allowed(user("restricted", "platform_admin", "u1"), every_level) == {0, 1, 2, 3}
}

test_a_caller_without_a_clearance_reads_nothing if {
	allowed({"role": "tenant_admin", "user_id": "u1"}, every_level) == set()
	allowed(user("top", "tenant_admin", "u1"), every_level) == set()
	allowed(user(null, "tenant_admin", "u1"), every_level) == set()
}

test_a_role_list_admits_the_listed_role_only if {
	chunks := [acl("internal", ["tenant_admin"], [])]
	allowed(user("confidential", "tenant_admin", "u1"), chunks) == {0}
	allowed(user("internal", "tenant_user", "u1"), chunks) == set()
}

test_a_user_list_alone_closes_the_chunk_to_everyone_else if {
	chunks := [acl("internal", [], ["u7"])]
	allowed(user("internal", "tenant_user", "u7"), chunks) == {0}
	allowed(user("internal", "tenant_user", "u1"), chunks) == set()
	allowed(user("confidential", "tenant_admin", "u1"), chunks) == set()
}

test_either_list_admits if {
	chunks := [acl("internal", ["tenant_admin"], ["u7"])]
	allowed(user("internal", "tenant_user", "u7"), chunks) == {0}
	allowed(user("confidential", "tenant_admin", "u1"), chunks) == {0}
	allowed(user("internal", "tenant_user", "u1"), chunks) == set()
}

test_a_listed_reader_still_needs_the_clearance if {
	chunks := [acl("confidential", ["tenant_user"], ["u1"])]
	allowed(user("internal", "tenant_user", "u1"), chunks) == set()
}

test_a_caller_without_a_user_or_role_matches_no_list if {
	chunks := [acl("internal", [""], [""])]
	allowed(user("internal", "", ""), chunks) == set()
}

test_a_chunk_from_before_acls_is_internal_and_open if {
	chunks := [{}, {"classification": null, "allowed_roles": null, "allowed_users": null}]
	allowed(user("internal", "tenant_user", "u1"), chunks) == {0, 1}
	allowed(user("public", "tenant_user", "u1"), chunks) == set()
}

test_an_acl_the_contract_does_not_write_admits_nobody if {
	chunks := [
		{"classification": "secret"},
		{"classification": 2},
		{"classification": "internal", "allowed_roles": "tenant_user"},
		{"classification": "internal", "allowed_users": {"u1": true}},
		{"classification": "internal", "allowed_roles": 0, "allowed_users": false},
		{"classification": "internal", "allowed_roles": "", "allowed_users": {}},
		{"classification": []},
		{"classification": ["public", "restricted"]},
		{"classification": "internal", "allowed_roles": ["tenant_user"], "allowed_users": 0},
		{"classification": "internal", "allowed_roles": "x", "allowed_users": ["u1"]},
		{"classification": "internal", "allowed_roles": ["tenant_user"], "allowed_users": {}},
	]
	allowed(user("restricted", "tenant_user", "u1"), chunks) == set()
}

test_each_chunk_of_a_batch_is_decided_on_its_own if {
	chunks := [
		acl("internal", [], []),
		acl("confidential", [], []),
		acl("internal", ["tenant_admin"], []),
		acl("public", [], ["u1"]),
		acl("internal", [], []),
	]
	allowed(user("internal", "tenant_user", "u1"), chunks) == {0, 3, 4}
}

test_no_chunks_is_an_empty_answer if {
	allowed(user("internal", "tenant_user", "u1"), []) == set()
}
