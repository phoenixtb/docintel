package com.docintel.admin.domain

import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import kotlin.test.assertEquals

class CacheStatsScopeTest {

    @Test
    fun `a platform admin through the gateway sees the whole cache`() {
        assertEquals(
            CacheStatsScope.AllTenants,
            CacheStatsScope.of(Caller("platform", CoarseRole.PLATFORM_ADMIN, CallerKind.GATEWAY)),
        )
    }

    @ParameterizedTest
    @EnumSource(value = CoarseRole::class, names = ["TENANT_ADMIN", "TENANT_USER"])
    fun `a tenant role sees its own tenant's entries`(role: CoarseRole) {
        assertEquals(
            CacheStatsScope.OneTenant("tenant-a"),
            CacheStatsScope.of(Caller("tenant-a", role, CallerKind.GATEWAY)),
        )
    }

    @Test
    fun `a backend service claiming platform_admin sees only the tenant its token is signed for`() {
        assertEquals(
            CacheStatsScope.OneTenant("tenant-a"),
            CacheStatsScope.of(Caller("tenant-a", CoarseRole.PLATFORM_ADMIN, CallerKind.SERVICE)),
        )
    }
}
