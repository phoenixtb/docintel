package docintel.chunk

import rego.v1

# Which of the chunks retrieved for a query the caller may read. Asked once per query by
# OpaChunkValidator in rag-service, after the Qdrant filter that applies the same rule.
# The rule: docs/contracts/document-acl.md.
#
# Input:
#   input.user.clearance  "public" | "internal" | "confidential" | "restricted"; absent = none
#   input.user.role       coarse role: tenant_user | tenant_admin | platform_admin
#   input.user.user_id    user id, "" for a service caller
#   input.chunks          array of {classification, allowed_roles, allowed_users}
#
# Result: `allowed`, the set of indexes into input.chunks the caller may read.
# Anything the contract does not write (unknown classification, a list that is no array)
# is readable by nobody.

order := {
	"public": 0,
	"internal": 1,
	"confidential": 2,
	"restricted": 3,
}

allowed contains i if {
	some i, chunk in input.chunks
	readable(input.user, chunk)
}

readable(user, chunk) if {
	order[user.clearance] >= order[classification(chunk)]

	# Both lists must be lists (or absent) before either is read: one malformed list
	# closes the chunk even when the other names the caller.
	is_array(names(chunk, "allowed_roles"))
	is_array(names(chunk, "allowed_users"))
	listed(user, chunk)
}

# A chunk written before ACLs existed has no classification: internal.
classification(chunk) := "internal" if object.get(chunk, "classification", null) == null

classification(chunk) := c if {
	c := object.get(chunk, "classification", null)
	c != null
}

names(chunk, key) := [] if object.get(chunk, key, null) == null

names(chunk, key) := v if {
	v := object.get(chunk, key, null)
	is_array(v)
}

# Open: neither list names anyone.
listed(user, chunk) if {
	count(names(chunk, "allowed_roles")) == 0
	count(names(chunk, "allowed_users")) == 0
}

listed(user, chunk) if {
	user.role != ""
	user.role in names(chunk, "allowed_roles")
}

listed(user, chunk) if {
	user.user_id != ""
	user.user_id in names(chunk, "allowed_users")
}
