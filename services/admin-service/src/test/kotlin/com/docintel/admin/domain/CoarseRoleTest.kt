package com.docintel.admin.domain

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
}
