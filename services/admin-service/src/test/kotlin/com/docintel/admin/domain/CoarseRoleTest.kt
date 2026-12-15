package com.docintel.admin.domain

import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CoarseRoleTest {

    @ParameterizedTest
    @EnumSource(CoarseRole::class)
    fun `parses each role from its wire name`(role: CoarseRole) {
        assertEquals(role, CoarseRole.fromWireName(role.wireName))
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "admin", "PLATFORM_ADMIN", "Platform_Admin", " platform_admin", "superuser"])
    fun `rejects names that are not exactly a wire name`(name: String) {
        assertNull(CoarseRole.fromWireName(name))
    }

    @Test
    fun `a grant without role keys means tenant user`() {
        assertEquals(CoarseRole.TENANT_USER, CoarseRole.highestOf(emptyList()))
    }

    @Test
    fun `a grant with several role keys means the highest of them`() {
        assertEquals(CoarseRole.PLATFORM_ADMIN, CoarseRole.highestOf(listOf("tenant_user", "platform_admin", "tenant_admin")))
        assertEquals(CoarseRole.TENANT_ADMIN, CoarseRole.highestOf(listOf("tenant_user", "tenant_admin")))
    }

    @Test
    fun `unknown role keys are ignored`() {
        assertEquals(CoarseRole.TENANT_ADMIN, CoarseRole.highestOf(listOf("auditor", "tenant_admin")))
        assertEquals(CoarseRole.TENANT_USER, CoarseRole.highestOf(listOf("auditor")))
    }
}
