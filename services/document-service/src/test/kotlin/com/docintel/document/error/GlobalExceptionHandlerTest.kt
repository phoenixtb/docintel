package com.docintel.document.error

import org.hibernate.exception.ConstraintViolationException
import com.fasterxml.jackson.databind.exc.InvalidFormatException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.mock.http.MockHttpInputMessage
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.orm.ObjectOptimisticLockingFailureException
import java.sql.SQLException

@ExtendWith(OutputCaptureExtension::class)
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
        assertEquals(code, response.body!!.properties!!["code"])
    }

    @Test
    fun `a constraint nobody mapped, or none at all, stays an internal error`() {
        for (unmapped in listOf("documents_status_check", "chunks_pkey", null)) {
            val response = handler.handleIntegrityViolation(violation(unmapped))

            assertEquals(500, response.statusCode.value())
            assertEquals("INTERNAL_ERROR", response.body!!.properties!!["code"])
        }
        assertEquals(500, handler.handleIntegrityViolation(DataIntegrityViolationException("no cause")).statusCode.value())
    }

    @Test
    fun `a lost race on one document is a conflict the caller can retry`() {
        val response = handler.handleConcurrentChange(ObjectOptimisticLockingFailureException("Document", "id"))

        assertEquals(409, response.statusCode.value())
        assertEquals("DOCUMENT_CONFLICT", response.body!!.properties!!["code"])
    }

    @Test
    fun `a refused request is logged with the names involved and never the value sent`(output: CapturedOutput) {
        val unreadable = HttpMessageNotReadableException(
            "JSON parse error: secret-value",
            InvalidFormatException.from(null, "secret-value is no UUID", "secret-value", java.util.UUID::class.java)
                .also { it.prependPath(Any(), "dataSourceId") },
            MockHttpInputMessage(ByteArray(0)),
        )

        assertEquals(400, handler.handleUnreadableBody(unreadable).statusCode.value())

        assertTrue(output.out.contains("Refused 400 MALFORMED_REQUEST: body not readable (InvalidFormatException), field dataSourceId"))
        assertFalse(output.out.contains("secret-value"))
    }

    @Test
    fun `an unreadable body without a mapped field is logged with its cause alone`(output: CapturedOutput) {
        handler.handleUnreadableBody(HttpMessageNotReadableException("Required request body is missing", MockHttpInputMessage(ByteArray(0))))

        assertTrue(output.out.contains("body not readable (HttpMessageNotReadableException), field -"))
    }
}
