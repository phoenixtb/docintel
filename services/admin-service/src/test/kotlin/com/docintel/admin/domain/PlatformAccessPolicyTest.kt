package com.docintel.admin.domain

import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlatformAccessPolicyTest {

    @Test
    fun `a platform admin through the gateway may act on the platform`() {
        val caller = Caller("platform", CoarseRole.PLATFORM_ADMIN, CallerKind.GATEWAY)

        assertEquals(PlatformAccessDecision.Allowed, PlatformAccessPolicy.check(caller))
        assertTrue(PlatformAccessPolicy.actsForThePlatform(caller))
    }

    @ParameterizedTest
    @EnumSource(value = CoarseRole::class, names = ["TENANT_ADMIN", "TENANT_USER"])
    fun `a tenant role through the gateway may not act on the platform`(role: CoarseRole) {
        val caller = Caller("tenant-a", role, CallerKind.GATEWAY)

        assertEquals(
            PlatformAccessDecision.Denied(PlatformAccessDenial.NOT_PLATFORM_ADMIN),
            PlatformAccessPolicy.check(caller),
        )
        assertFalse(PlatformAccessPolicy.actsForThePlatform(caller))
    }

    @ParameterizedTest
    @EnumSource(CoarseRole::class)
    fun `a backend service may not act on the platform whatever role it claims`(role: CoarseRole) {
        val caller = Caller("tenant-a", role, CallerKind.SERVICE)

        assertEquals(
            PlatformAccessDecision.Denied(PlatformAccessDenial.SERVICE_CALLER),
            PlatformAccessPolicy.check(caller),
        )
        assertFalse(PlatformAccessPolicy.actsForThePlatform(caller))
    }
}
