package com.docintel.document.domain

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class DocumentAclTest {

    private val admin = AclSubject("tenant_admin", Classification.CONFIDENTIAL, "u-admin")
    private val member = AclSubject("tenant_user", Classification.INTERNAL, "u-member")

    private fun acl(level: Classification, roles: List<String> = emptyList(), users: List<String> = emptyList()) =
        DocumentAcl(level, roles, users)

    private fun refusal(decision: AclDecision): AclRefusal = assertIs<AclDecision.Refused>(decision).reason

    // ── reading ──────────────────────────────────────────────────────────────

    @Test
    fun `a document without listed roles or users is open to every clearance that covers it`() {
        assertTrue(acl(Classification.INTERNAL).permits(member))
        assertTrue(acl(Classification.PUBLIC).permits(member))
        assertTrue(acl(Classification.CONFIDENTIAL).permits(admin))
    }

    @Test
    fun `a clearance below the classification never reads, whatever else is listed`() {
        assertFalse(acl(Classification.CONFIDENTIAL).permits(member))
        assertFalse(acl(Classification.CONFIDENTIAL, roles = listOf("tenant_user")).permits(member))
        assertFalse(acl(Classification.CONFIDENTIAL, users = listOf("u-member")).permits(member))
        assertFalse(acl(Classification.RESTRICTED).permits(admin))
    }

    @Test
    fun `listed roles shut out the other roles`() {
        val adminsOnly = acl(Classification.INTERNAL, roles = listOf("tenant_admin"))

        assertTrue(adminsOnly.permits(admin))
        assertFalse(adminsOnly.permits(member))
    }

    @Test
    fun `a named user reads without a listed role, and naming users alone shuts out everyone else`() {
        val named = acl(Classification.INTERNAL, users = listOf("u-member"))

        assertTrue(named.permits(member))
        assertFalse(named.permits(admin))
        assertTrue(acl(Classification.INTERNAL, roles = listOf("tenant_admin"), users = listOf("u-member")).permits(member))
    }

    @Test
    fun `a caller without a clearance, such as a service, reads nothing`() {
        assertFalse(acl(Classification.PUBLIC).permits(AclSubject(null, null, null)))
    }

    // ── asking for an ACL ────────────────────────────────────────────────────

    @Test
    fun `nothing asked for is internal and open`() {
        val granted = assertIs<AclDecision.Granted>(DocumentAcl.requested(null, null, null, member))

        assertEquals(DocumentAcl.DEFAULT, granted.acl)
    }

    @Test
    fun `roles and users are stored sorted and once, so equal ACLs compare equal`() {
        val granted = assertIs<AclDecision.Granted>(
            DocumentAcl.requested(
                "confidential", listOf("tenant_user", "tenant_admin", "tenant_user"), listOf("b", "a", "b"), admin,
            )
        )

        assertEquals(acl(Classification.CONFIDENTIAL, listOf("tenant_admin", "tenant_user"), listOf("a", "b")), granted.acl)
    }

    @Test
    fun `an unknown classification, role or user id is refused as invalid`() {
        assertEquals(AclRefusal.INVALID, refusal(DocumentAcl.requested("secret", null, null, admin)))
        assertEquals(AclRefusal.INVALID, refusal(DocumentAcl.requested("Internal", null, null, admin)))
        assertEquals(AclRefusal.INVALID, refusal(DocumentAcl.requested(null, listOf("auditor"), null, admin)))
        assertEquals(AclRefusal.INVALID, refusal(DocumentAcl.requested(null, null, listOf("u admin"), admin)))
        assertEquals(AclRefusal.INVALID, refusal(DocumentAcl.requested(null, null, listOf(""), admin)))
        assertEquals(AclRefusal.INVALID, refusal(DocumentAcl.requested(null, null, listOf("x".repeat(65)), admin)))
    }

    @Test
    fun `a null inside a list is refused as invalid, not read as nobody`() {
        assertEquals(AclRefusal.INVALID, refusal(DocumentAcl.requested(null, listOf("tenant_admin", null), null, admin)))
        assertEquals(AclRefusal.INVALID, refusal(DocumentAcl.requested(null, null, listOf(null), admin)))
    }

    @Test
    fun `at most fifty users can be named`() {
        val fifty = (1..49).map { "u$it" } + "u-admin"

        assertIs<AclDecision.Granted>(DocumentAcl.requested(null, null, fifty, admin))
        assertEquals(AclRefusal.INVALID, refusal(DocumentAcl.requested(null, null, fifty + "u50", admin)))
    }

    @Test
    fun `a classification above the uploader's clearance is refused, one at it is granted`() {
        assertEquals(AclRefusal.ABOVE_CLEARANCE, refusal(DocumentAcl.requested("restricted", null, null, admin)))
        assertEquals(AclRefusal.ABOVE_CLEARANCE, refusal(DocumentAcl.requested("confidential", null, null, member)))
        assertIs<AclDecision.Granted>(DocumentAcl.requested("confidential", null, null, admin))
    }

    @Test
    fun `an ACL that would shut out the uploader is refused`() {
        assertEquals(AclRefusal.EXCLUDES_UPLOADER, refusal(DocumentAcl.requested(null, listOf("tenant_user"), null, admin)))
        assertEquals(AclRefusal.EXCLUDES_UPLOADER, refusal(DocumentAcl.requested(null, null, listOf("someone-else"), admin)))
        assertIs<AclDecision.Granted>(DocumentAcl.requested(null, listOf("tenant_user"), listOf("u-admin"), admin))
    }

    @Test
    fun `a caller that is not a user cannot ask for an ACL`() {
        val service = AclSubject(null, null, null)

        assertEquals(AclRefusal.REQUIRES_USER, refusal(DocumentAcl.requested("public", null, null, service)))
    }

    @Test
    fun `an invalid ACL is reported as invalid before the caller is looked at`() {
        assertEquals(AclRefusal.INVALID, refusal(DocumentAcl.requested("secret", null, null, AclSubject(null, null, null))))
    }
}
