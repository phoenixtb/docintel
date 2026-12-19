package com.docintel.document.repository

import com.docintel.document.entity.DataSource
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.repository.query.Param
import org.springframework.data.jpa.repository.Query
import org.springframework.data.jpa.repository.Modifying
import org.springframework.stereotype.Repository
import java.util.UUID

@Repository
interface DataSourceRepository : JpaRepository<DataSource, UUID> {

    fun findByIdAndTenantId(id: UUID, tenantId: String): DataSource?

    fun findByTenantId(tenantId: String): List<DataSource>

    /** One statement; a document still pointing at a data source goes with it (ON DELETE CASCADE). */
    @Modifying
    @Query("DELETE FROM DataSource d WHERE d.tenantId = :tenantId")
    fun deleteByTenantId(@Param("tenantId") tenantId: String): Int
}
