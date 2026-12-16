package com.docintel.document.tenant

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals

class TenantContextHolderTest {

    @AfterEach
    fun clear() = TenantContextHolder.clear()

    @Test
    fun `a thread nothing has set acts for no tenant with the least privileged role`() {
        assertEquals(TenantContext(tenantId = "", userRole = "tenant_user", userId = ""), TenantContextHolder.get())
    }

    @Test
    fun `a thread nothing has set never acts as tenant default`() {
        assertEquals("", TenantContextHolder.getTenantId())
    }

    @Test
    fun `code that needs a tenant fails on a thread without one`() {
        assertThrows<IllegalStateException> { TenantContextHolder.requireTenantId() }
    }

    @Test
    fun `code that needs a tenant gets the one that was set`() {
        TenantContextHolder.setTenantId("tenant-a")

        assertEquals("tenant-a", TenantContextHolder.requireTenantId())
    }

    @Test
    fun `a scheduler elevating without a tenant acts as platform admin for no tenant`() {
        TenantContextHolder.setUserRole("platform_admin")

        assertEquals(TenantContext(tenantId = "", userRole = "platform_admin", userId = ""), TenantContextHolder.get())
    }

    @Test
    fun `a stream consumer setting a tenant keeps the least privileged role`() {
        TenantContextHolder.setTenantId("tenant-a")

        assertEquals(TenantContext(tenantId = "tenant-a", userRole = "tenant_user", userId = ""), TenantContextHolder.get())
    }
}
