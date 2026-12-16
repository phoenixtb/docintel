package com.docintel.admin.domain

import com.docintel.admin.domain.CoarseRole.PLATFORM_ADMIN
import com.docintel.admin.domain.CoarseRole.TENANT_ADMIN
import com.docintel.admin.domain.CoarseRole.TENANT_USER
import com.docintel.admin.domain.RoleAssignmentDenial.CALLER_CANNOT_ASSIGN_ROLES
import com.docintel.admin.domain.RoleAssignmentDenial.OUTSIDE_CALLER_TENANT
import com.docintel.admin.domain.RoleAssignmentDenial.PLATFORM_ADMIN_RESERVED
import com.docintel.admin.domain.RoleAssignmentDenial.TARGET_IS_PLATFORM_ADMIN
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import kotlin.test.assertEquals

class RoleAssignmentPolicyTest {

    private val platformAdmin = Caller(tenantId = "platform", role = PLATFORM_ADMIN, kind = CallerKind.GATEWAY)
    private val adminOfA = Caller(tenantId = "tenant-a", role = TENANT_ADMIN, kind = CallerKind.GATEWAY)
    private val userOfA = Caller(tenantId = "tenant-a", role = TENANT_USER, kind = CallerKind.GATEWAY)

    @ParameterizedTest
    @EnumSource(CoarseRole::class)
    fun `platform admin may assign every role in another tenant`(role: CoarseRole) {
        assertEquals(RoleAssignmentDecision.Allowed, RoleAssignmentPolicy.decideBeforeLookup(platformAdmin, "tenant-a", role))
    }

    @Test
    fun `platform admin may assign platform_admin in their own tenant`() {
        assertEquals(RoleAssignmentDecision.Allowed, RoleAssignmentPolicy.decideBeforeLookup(platformAdmin, "platform", PLATFORM_ADMIN))
    }

    @Test
    fun `tenant admin may make a user of their own tenant a tenant admin`() {
        assertEquals(RoleAssignmentDecision.Allowed, RoleAssignmentPolicy.decideBeforeLookup(adminOfA, "tenant-a", TENANT_ADMIN))
    }

    @Test
    fun `tenant admin may make a user of their own tenant a tenant user`() {
        assertEquals(RoleAssignmentDecision.Allowed, RoleAssignmentPolicy.decideBeforeLookup(adminOfA, "tenant-a", TENANT_USER))
    }

    @Test
    fun `tenant admin may not assign platform_admin even in their own tenant`() {
        assertEquals(
            RoleAssignmentDecision.Denied(PLATFORM_ADMIN_RESERVED),
            RoleAssignmentPolicy.decideBeforeLookup(adminOfA, "tenant-a", PLATFORM_ADMIN),
        )
    }

    @ParameterizedTest
    @EnumSource(CoarseRole::class)
    fun `tenant admin may not assign any role in another tenant`(role: CoarseRole) {
        assertEquals(
            RoleAssignmentDecision.Denied(OUTSIDE_CALLER_TENANT),
            RoleAssignmentPolicy.decideBeforeLookup(adminOfA, "tenant-b", role),
        )
    }

    @ParameterizedTest
    @EnumSource(CoarseRole::class)
    fun `tenant user may not assign any role in their own tenant`(role: CoarseRole) {
        assertEquals(
            RoleAssignmentDecision.Denied(CALLER_CANNOT_ASSIGN_ROLES),
            RoleAssignmentPolicy.decideBeforeLookup(userOfA, "tenant-a", role),
        )
    }

    @Test
    fun `tenant user may not assign a role in another tenant`() {
        assertEquals(
            RoleAssignmentDecision.Denied(CALLER_CANNOT_ASSIGN_ROLES),
            RoleAssignmentPolicy.decideBeforeLookup(userOfA, "tenant-b", TENANT_USER),
        )
    }

    // ---- With the target user's current role ----------------------------------------------

    @ParameterizedTest
    @EnumSource(value = CoarseRole::class, names = ["TENANT_ADMIN", "TENANT_USER"])
    fun `tenant admin may not change the role of a user who currently is a platform admin`(requested: CoarseRole) {
        assertEquals(
            RoleAssignmentDecision.Denied(TARGET_IS_PLATFORM_ADMIN),
            RoleAssignmentPolicy.decide(adminOfA, "tenant-a", requested, targetCurrentRole = PLATFORM_ADMIN),
        )
    }

    @ParameterizedTest
    @EnumSource(value = CoarseRole::class, names = ["TENANT_ADMIN", "TENANT_USER"])
    fun `tenant admin may change the role of a tenant admin or tenant user of their own tenant`(current: CoarseRole) {
        assertEquals(
            RoleAssignmentDecision.Allowed,
            RoleAssignmentPolicy.decide(adminOfA, "tenant-a", TENANT_USER, targetCurrentRole = current),
        )
    }

    @ParameterizedTest
    @EnumSource(CoarseRole::class)
    fun `platform admin may change the role of a user who currently is a platform admin`(requested: CoarseRole) {
        assertEquals(
            RoleAssignmentDecision.Allowed,
            RoleAssignmentPolicy.decide(platformAdmin, "tenant-a", requested, targetCurrentRole = PLATFORM_ADMIN),
        )
    }

    @Test
    fun `the full rule keeps the denials that need no target`() {
        assertEquals(
            RoleAssignmentDecision.Denied(PLATFORM_ADMIN_RESERVED),
            RoleAssignmentPolicy.decide(adminOfA, "tenant-a", PLATFORM_ADMIN, targetCurrentRole = TENANT_USER),
        )
        assertEquals(
            RoleAssignmentDecision.Denied(OUTSIDE_CALLER_TENANT),
            RoleAssignmentPolicy.decide(adminOfA, "tenant-b", TENANT_USER, targetCurrentRole = TENANT_USER),
        )
        assertEquals(
            RoleAssignmentDecision.Denied(CALLER_CANNOT_ASSIGN_ROLES),
            RoleAssignmentPolicy.decide(userOfA, "tenant-a", TENANT_USER, targetCurrentRole = TENANT_USER),
        )
    }
}
