package com.docintel.document.filter

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest

class IdentityHeaderRequestTest {

    private val identity = VerifiedIdentity(
        tenantId = "tenant-a", userId = "user-1", role = "tenant_user", roles = listOf("documents:r"),
        clearance = "internal", email = null, name = null, requestId = "req-1",
    )

    private fun inbound() = MockHttpServletRequest("GET", "/internal/documents").apply {
        addHeader("X-Tenant-Id", "tenant-b")
        addHeader("X-User-Id", "someone-else")
        addHeader("X-User-Role", "platform_admin")
        addHeader("X-User-Roles", "documents:delete_all")
        addHeader("X-User-Department", "finance")
        addHeader("X-Org-Id", "org-9")
        addHeader("X-Request-Id", "req-1")
        addHeader("Idempotency-Key", "key-1")
    }

    @Test
    fun `answers identity headers from the verified identity, whatever the request carried`() {
        val request = IdentityHeaderRequest(inbound(), IdentityHeaderRequest.of(identity))

        assertEquals("tenant-a", request.getHeader("X-Tenant-Id"))
        assertEquals("user-1", request.getHeader("X-User-Id"))
        assertEquals("tenant_user", request.getHeader("X-User-Role"))
        assertEquals("documents:r", request.getHeader("X-User-Roles"))
        assertEquals("internal", request.getHeader("X-User-Clearance"))
    }

    @Test
    fun `hides identity headers the verified identity does not have`() {
        val request = IdentityHeaderRequest(inbound(), IdentityHeaderRequest.of(identity))

        assertNull(request.getHeader("X-User-Department"))
        assertNull(request.getHeader("X-Org-Id"))
        assertNull(request.getHeader("X-User-Email"))
        assertFalse(request.getHeaders("X-User-Department").hasMoreElements())
    }

    @Test
    fun `matches header names without regard to case`() {
        val request = IdentityHeaderRequest(inbound(), IdentityHeaderRequest.of(identity))

        assertEquals("tenant_user", request.getHeader("x-user-role"))
        assertEquals(listOf("tenant_user"), request.getHeaders("X-USER-ROLE").toList())
        assertNull(request.getHeader("x-org-id"))
    }

    @Test
    fun `answers the typed header accessors from the verified identity too`() {
        val inbound = MockHttpServletRequest().apply {
            addHeader("X-User-Level", "9")
            addHeader("X-Tenant-Since", "Wed, 16 Dec 2026 10:00:00 GMT")
            addHeader("Content-Length", "12")
        }

        val request = IdentityHeaderRequest(inbound, mapOf("X-Tenant-Id" to "tenant-a"))

        assertEquals(-1, request.getIntHeader("X-User-Level"))
        assertEquals(-1L, request.getDateHeader("X-Tenant-Since"))
        assertEquals(12, request.getIntHeader("Content-Length"))
    }

    @Test
    fun `passes every other header through`() {
        val request = IdentityHeaderRequest(inbound(), IdentityHeaderRequest.of(identity))

        assertEquals("req-1", request.getHeader("X-Request-Id"))
        assertEquals("key-1", request.getHeader("Idempotency-Key"))
    }

    @Test
    fun `lists the verified identity headers and no inbound identity header`() {
        val names = IdentityHeaderRequest(inbound(), IdentityHeaderRequest.of(identity))
            .headerNames.toList().map { it.lowercase() }

        assertTrue(names.containsAll(listOf("x-request-id", "idempotency-key", "x-tenant-id", "x-user-role")), "$names")
        assertFalse("x-org-id" in names || "x-user-department" in names, "$names")
        assertEquals(names.size, names.toSet().size, "no header is listed twice: $names")
    }

    @Test
    fun `a service caller has the tenant it signed and nothing about a user`() {
        val request = IdentityHeaderRequest(inbound(), IdentityHeaderRequest.ofService("tenant-b"))

        assertEquals("tenant-b", request.getHeader("X-Tenant-Id"))
        assertNull(request.getHeader("X-User-Id"))
        assertNull(request.getHeader("X-User-Role"))
        assertNull(request.getHeader("X-User-Roles"))
    }

    @Test
    fun `sends an empty permission list rather than no header for a user without permissions`() {
        val headers = IdentityHeaderRequest.of(identity.copy(roles = emptyList(), tenantId = ""))

        assertEquals("", headers["X-User-Roles"])
        assertFalse("X-Tenant-Id" in headers, "a blank tenant is no tenant")
    }
}
