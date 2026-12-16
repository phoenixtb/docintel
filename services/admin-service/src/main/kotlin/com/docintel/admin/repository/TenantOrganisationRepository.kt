package com.docintel.admin.repository

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import java.util.UUID

/**
 * The Zitadel organisation id admin-service chose for a tenant (admin.tenant_zitadel_orgs), and
 * whether the tenant id is retired: a deleted tenant's row stays, with `deleted_at` set, so the
 * id is never handed to another tenant.
 *
 * [reserve] runs outside any transaction: the statement commits on its own, so the id is
 * durable before the Zitadel call that uses it, and no transaction stays open across that call.
 */
@Repository
class TenantOrganisationRepository(private val jdbcTemplate: JdbcTemplate) {

    /**
     * The id reserved for [tenantId], reserving a new random one first if there is none; null
     * when the tenant id is retired. A retry after a partial failure, or a concurrent creation,
     * gets the id reserved first.
     */
    fun reserve(tenantId: String): String? {
        jdbcTemplate.update(
            """
            INSERT INTO admin.tenant_zitadel_orgs (tenant_id, zitadel_org_id) VALUES (?, ?)
            ON CONFLICT (tenant_id) DO NOTHING
            """.trimIndent(),
            tenantId, UUID.randomUUID().toString(),
        )
        return jdbcTemplate.query(
            "SELECT zitadel_org_id FROM admin.tenant_zitadel_orgs WHERE tenant_id = ? AND deleted_at IS NULL",
            { rs, _ -> rs.getString(1) }, tenantId,
        ).firstOrNull()
    }

    /**
     * Retires [tenantId] for good. A tenant created before reservations existed has no row; it
     * gets one with a placeholder organisation id that admin-service never sends to Zitadel.
     * Retiring again keeps the first `deleted_at`. Callers run it in the transaction that
     * deletes the tenant row, so a tenant id is never free between the two.
     */
    fun retire(tenantId: String) {
        jdbcTemplate.update(
            """
            INSERT INTO admin.tenant_zitadel_orgs AS t (tenant_id, zitadel_org_id, deleted_at) VALUES (?, ?, NOW())
            ON CONFLICT (tenant_id) DO UPDATE SET deleted_at = COALESCE(t.deleted_at, EXCLUDED.deleted_at)
            """.trimIndent(),
            tenantId, UUID.randomUUID().toString(),
        )
    }
}
