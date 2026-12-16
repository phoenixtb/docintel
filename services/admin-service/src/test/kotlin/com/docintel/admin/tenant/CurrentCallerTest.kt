package com.docintel.admin.tenant

import com.docintel.admin.domain.Caller
import com.docintel.admin.domain.CallerKind
import com.docintel.admin.domain.CoarseRole
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CurrentCallerTest {

    @AfterEach
    fun clear() = TenantContextHolder.clear()

    @Test
    fun `a caller with an unrecognised role header is treated as a tenant user`() {
        assertEquals(
            Caller("tenant-a", CoarseRole.TENANT_USER, CallerKind.GATEWAY),
            TenantContext(tenantId = "tenant-a", userRole = "root", userId = "u1", callerKind = CallerKind.GATEWAY).toCaller(),
        )
    }

    @Test
    fun `a caller keeps a recognised role header and its caller kind`() {
        assertEquals(
            Caller("platform", CoarseRole.PLATFORM_ADMIN, CallerKind.SERVICE),
            TenantContext(tenantId = "platform", userRole = "platform_admin", userId = "", callerKind = CallerKind.SERVICE).toCaller(),
        )
    }

    @Test
    fun `a thread outside a request has no tenant, the least privileged role and no caller`() {
        val context = TenantContextHolder.get()

        assertEquals("", context.tenantId)
        assertEquals("tenant_user", context.userRole)
        assertNull(context.callerKind)
    }

    @Test
    fun `a thread outside a request never acts as tenant default`() {
        assertEquals("", TenantContextHolder.getTenantId())
    }

    @Test
    fun `no authorisation decision can be made for a thread outside a request`() {
        assertThrows<IllegalStateException> { TenantContextHolder.get().toCaller() }
    }

    @Test
    fun `clearing the context returns the thread to no tenant`() {
        TenantContextHolder.set(TenantContext("tenant-a", "tenant_admin", "u1", CallerKind.GATEWAY))

        TenantContextHolder.clear()

        assertEquals(TenantContextHolder.NO_REQUEST, TenantContextHolder.get())
    }
}
