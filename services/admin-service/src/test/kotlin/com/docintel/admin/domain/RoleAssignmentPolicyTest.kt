package com.docintel.admin.domain

import com.docintel.admin.domain.CoarseRole.PLATFORM_ADMIN
import com.docintel.admin.domain.CoarseRole.TENANT_ADMIN
import com.docintel.admin.domain.CoarseRole.TENANT_USER
import com.docintel.admin.domain.RoleAssignmentDenial.CALLER_CANNOT_ASSIGN_ROLES
import com.docintel.admin.domain.RoleAssignmentDenial.OUTSIDE_CALLER_TENANT
import com.docintel.admin.domain.RoleAssignmentDenial.PLATFORM_ADMIN_RESERVED
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import kotlin.test.assertEquals

class RoleAssignmentPolicyTest {

    private val platformAdmin = Caller(tenantId = "platform", role = PLATFORM_ADMIN)
    private val adminOfA = Caller(tenantId = "tenant-a", role = TENANT_ADMIN)
    private val userOfA = Caller(tenantId = "tenant-a", role = TENANT_USER)

    @ParameterizedTest
    @EnumSource(CoarseRole::class)
    fun `platform admin may assign every role in another tenant`(role: CoarseRole) {
        assertEquals(RoleAssignmentDecision.Allowed, RoleAssignmentPolicy.decide(platformAdmin, "tenant-a", role))
    }

    @Test
    fun `platform admin may assign platform_admin in their own tenant`() {
        assertEquals(RoleAssignmentDecision.Allowed, RoleAssignmentPolicy.decide(platformAdmin, "platform", PLATFORM_ADMIN))
    }

    @Test
    fun `tenant admin may make a user of their own tenant a tenant admin`() {
        assertEquals(RoleAssignmentDecision.Allowed, RoleAssignmentPolicy.decide(adminOfA, "tenant-a", TENANT_ADMIN))
    }

    @Test
    fun `tenant admin may make a user of their own tenant a tenant user`() {
        assertEquals(RoleAssignmentDecision.Allowed, RoleAssignmentPolicy.decide(adminOfA, "tenant-a", TENANT_USER))
    }

    @Test
    fun `tenant admin may not assign platform_admin even in their own tenant`() {
        assertEquals(
            RoleAssignmentDecision.Denied(PLATFORM_ADMIN_RESERVED),
            RoleAssignmentPolicy.decide(adminOfA, "tenant-a", PLATFORM_ADMIN),
        )
    }

    @ParameterizedTest
    @EnumSource(CoarseRole::class)
    fun `tenant admin may not assign any role in another tenant`(role: CoarseRole) {
        assertEquals(
            RoleAssignmentDecision.Denied(OUTSIDE_CALLER_TENANT),
            RoleAssignmentPolicy.decide(adminOfA, "tenant-b", role),
        )
    }

    @ParameterizedTest
    @EnumSource(CoarseRole::class)
    fun `tenant user may not assign any role in their own tenant`(role: CoarseRole) {
        assertEquals(
            RoleAssignmentDecision.Denied(CALLER_CANNOT_ASSIGN_ROLES),
            RoleAssignmentPolicy.decide(userOfA, "tenant-a", role),
        )
    }

    @Test
    fun `tenant user may not assign a role in another tenant`() {
        assertEquals(
            RoleAssignmentDecision.Denied(CALLER_CANNOT_ASSIGN_ROLES),
            RoleAssignmentPolicy.decide(userOfA, "tenant-b", TENANT_USER),
        )
    }
}
