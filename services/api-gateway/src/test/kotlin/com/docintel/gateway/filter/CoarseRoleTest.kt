package com.docintel.gateway.filter

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class CoarseRoleTest {

    @Test
    fun `maps the platform_admin claim to PLATFORM_ADMIN`() {
        assertEquals(CoarseRole.PLATFORM_ADMIN, CoarseRole.fromClaim("platform_admin"))
    }

    @Test
    fun `maps the tenant_admin claim to TENANT_ADMIN`() {
        assertEquals(CoarseRole.TENANT_ADMIN, CoarseRole.fromClaim("tenant_admin"))
    }

    @Test
    fun `maps the tenant_user claim to TENANT_USER`() {
        assertEquals(CoarseRole.TENANT_USER, CoarseRole.fromClaim("tenant_user"))
    }

    @Test
    fun `treats a missing claim as TENANT_USER`() {
        assertEquals(CoarseRole.TENANT_USER, CoarseRole.fromClaim(null))
    }

    @Test
    fun `treats an unknown or differently cased value as TENANT_USER`() {
        assertEquals(CoarseRole.TENANT_USER, CoarseRole.fromClaim("superuser"))
        assertEquals(CoarseRole.TENANT_USER, CoarseRole.fromClaim("PLATFORM_ADMIN"))
    }

    @Test
    fun `treats a non-string claim as TENANT_USER`() {
        assertEquals(CoarseRole.TENANT_USER, CoarseRole.fromClaim(listOf("platform_admin")))
    }
}
