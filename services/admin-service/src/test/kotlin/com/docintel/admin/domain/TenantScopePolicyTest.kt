package com.docintel.admin.domain

import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import kotlin.test.assertEquals

class TenantScopePolicyTest {

    @ParameterizedTest
    @EnumSource(CoarseRole::class)
    fun `every role may act on its own tenant`(role: CoarseRole) {
        assertEquals(TenantScopeDecision.Allowed, TenantScopePolicy.check(Caller("tenant-a", role, CallerKind.GATEWAY), "tenant-a"))
    }

    @Test
    fun `platform admin may act on another tenant`() {
        assertEquals(
            TenantScopeDecision.Allowed,
            TenantScopePolicy.check(Caller("platform", CoarseRole.PLATFORM_ADMIN, CallerKind.GATEWAY), "tenant-a"),
        )
    }

    @ParameterizedTest
    @EnumSource(value = CoarseRole::class, names = ["TENANT_ADMIN", "TENANT_USER"])
    fun `tenant roles may not act on another tenant`(role: CoarseRole) {
        assertEquals(
            TenantScopeDecision.OutsideCallerTenant,
            TenantScopePolicy.check(Caller("tenant-a", role, CallerKind.GATEWAY), "tenant-b"),
        )
    }

    @Test
    fun `tenant ids are compared exactly, not case-insensitively`() {
        assertEquals(
            TenantScopeDecision.OutsideCallerTenant,
            TenantScopePolicy.check(Caller("tenant-a", CoarseRole.TENANT_ADMIN, CallerKind.GATEWAY), "Tenant-A"),
        )
    }
}
