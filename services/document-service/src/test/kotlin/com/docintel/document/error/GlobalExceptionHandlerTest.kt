package com.docintel.document.error

import org.hibernate.exception.ConstraintViolationException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.orm.ObjectOptimisticLockingFailureException
import java.sql.SQLException

class GlobalExceptionHandlerTest {

    private val handler = GlobalExceptionHandler()

    private fun violation(constraint: String?) = DataIntegrityViolationException(
        "could not execute statement",
        ConstraintViolationException("violates constraint", SQLException("23503"), constraint),
    )

    @ParameterizedTest
    @CsvSource(
        "documents_tenant_id_fkey, 404, TENANT_NOT_FOUND",
        "data_sources_tenant_id_fkey, 404, TENANT_NOT_FOUND",
        "chunks_tenant_id_fkey, 404, TENANT_NOT_FOUND",
        "documents_data_source_id_fkey, 404, DATA_SOURCE_NOT_FOUND",
        "chunks_document_id_fkey, 404, DOCUMENT_NOT_FOUND",
        "documents_pkey, 409, DOCUMENT_CONFLICT",
    )
    fun `answers a refused constraint with the status and code of its cause`(constraint: String, status: Int, code: String) {
        val response = handler.handleIntegrityViolation(violation(constraint))

        assertEquals(status, response.statusCode.value())
        assertEquals(code, response.body!!.error.code)
    }

    @Test
    fun `a constraint nobody mapped, or none at all, stays an internal error`() {
        for (unmapped in listOf("documents_status_check", "chunks_pkey", null)) {
            val response = handler.handleIntegrityViolation(violation(unmapped))

            assertEquals(500, response.statusCode.value())
            assertEquals("INTERNAL_ERROR", response.body!!.error.code)
        }
        assertEquals(500, handler.handleIntegrityViolation(DataIntegrityViolationException("no cause")).statusCode.value())
    }

    @Test
    fun `a lost race on one document is a conflict the caller can retry`() {
        val response = handler.handleConcurrentChange(ObjectOptimisticLockingFailureException("Document", "id"))

        assertEquals(409, response.statusCode.value())
        assertEquals("DOCUMENT_CONFLICT", response.body!!.error.code)
    }
}
