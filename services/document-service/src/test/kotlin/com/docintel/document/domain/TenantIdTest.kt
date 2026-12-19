package com.docintel.document.domain

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The cases of docs/contracts/tenant-id.md; the same file exists in each service that has a TenantId. */
class TenantIdTest {

    @Test
    fun `accepts lowercase letters, digits and inner hyphens, two to fifty-three characters`() {
        listOf("ab", "e2e", "alpha", "acme-corp", "a1", "0a", "287391823012345678", "a".repeat(53), "a-b-c").forEach {
            assertTrue(TenantId.isValid(it), it)
        }
    }

    @Test
    fun `refuses what cannot be part of a bucket name, a collection name or a URL`() {
        listOf(
            null, "", "a", "a".repeat(54), "Alpha", "tenant_a", "-alpha", "alpha-", "al.pha", "al pha", "al/pha",
            "../alpha", "alpha?x=1", "alpha%2f", "älpha", "alpha\n", " alpha",
        ).forEach {
            assertFalse(TenantId.isValid(it), "$it")
        }
    }
}
