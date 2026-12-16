package com.docintel.admin.repository

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import java.util.UUID

/**
 * The Zitadel organisation id admin-service chose for a tenant (admin.tenant_zitadel_orgs).
 *
 * Callers use it outside any transaction: each statement commits on its own, so the id is
 * durable before the Zitadel call that uses it, and no transaction stays open across that call.
 */
@Repository
class TenantOrganisationRepository(private val jdbcTemplate: JdbcTemplate) {

    /**
     * The id reserved for [tenantId], reserving a new random one first if there is none. A
     * retry after a partial failure, or a concurrent creation, gets the id reserved first.
     */
    fun reserve(tenantId: String): String {
        jdbcTemplate.update(
            """
            INSERT INTO admin.tenant_zitadel_orgs (tenant_id, zitadel_org_id) VALUES (?, ?)
            ON CONFLICT (tenant_id) DO NOTHING
            """.trimIndent(),
            tenantId, UUID.randomUUID().toString(),
        )
        return jdbcTemplate.queryForObject(
            "SELECT zitadel_org_id FROM admin.tenant_zitadel_orgs WHERE tenant_id = ?",
            String::class.java, tenantId,
        )!!
    }

    /** Forgets the reservation once the tenant is deleted, so a later tenant of that id starts afresh. */
    fun release(tenantId: String) {
        jdbcTemplate.update("DELETE FROM admin.tenant_zitadel_orgs WHERE tenant_id = ?", tenantId)
    }
}
