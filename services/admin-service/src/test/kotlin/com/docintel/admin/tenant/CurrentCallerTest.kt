package com.docintel.admin.tenant

import com.docintel.admin.domain.Caller
import com.docintel.admin.domain.CoarseRole
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class CurrentCallerTest {

    @Test
    fun `a caller with an unrecognised role header is treated as a tenant user`() {
        assertEquals(
            Caller("tenant-a", CoarseRole.TENANT_USER),
            TenantContext(tenantId = "tenant-a", userRole = "root", userId = "u1").toCaller(),
        )
    }

    @Test
    fun `a caller keeps a recognised role header`() {
        assertEquals(
            Caller("platform", CoarseRole.PLATFORM_ADMIN),
            TenantContext(tenantId = "platform", userRole = "platform_admin", userId = "u1").toCaller(),
        )
    }
}
