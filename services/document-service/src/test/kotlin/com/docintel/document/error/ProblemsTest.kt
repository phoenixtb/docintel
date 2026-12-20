package com.docintel.document.error

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.slf4j.MDC
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder
import org.springframework.mock.web.MockHttpServletResponse
import kotlin.test.assertEquals

/** Pins the problem document (docs/contracts/errors.md) as a filter and as a handler write it. */
class ProblemsTest {

    private val members = setOf("type", "title", "status", "detail", "code", "request_id")

    @AfterEach
    fun clearRequestId() = MDC.remove("requestId")

    private fun assertIsTheContractBody(body: JsonNode) {
        assertEquals(members, body.fieldNames().asSequence().toSet())
        assertEquals("urn:docintel:problem:tenant-identity-missing", body["type"].asText())
        assertEquals("Forbidden", body["title"].asText())
        assertEquals(403, body["status"].asInt())
        assertEquals("The request carries no tenant identity.", body["detail"].asText())
        assertEquals("TENANT_IDENTITY_MISSING", body["code"].asText())
        assertEquals("req-7", body["request_id"].asText())
    }

    @Test
    fun `a filter writes a problem document with its status and media type`() {
        MDC.put("requestId", "req-7")
        val response = MockHttpServletResponse()

        writeProblem(response, 403, "TENANT_IDENTITY_MISSING", "The request carries no tenant identity.")

        assertEquals(403, response.status)
        assertEquals("application/problem+json;charset=UTF-8", response.contentType)
        assertIsTheContractBody(ObjectMapper().readTree(response.contentAsString))
    }

    @Test
    fun `a handler answers with the same members through the application's mapper`() {
        MDC.put("requestId", "req-7")

        val response = problemResponse(HttpStatus.FORBIDDEN, "TENANT_IDENTITY_MISSING", "The request carries no tenant identity.")

        assertEquals(HttpStatus.FORBIDDEN, response.statusCode)
        assertEquals(MediaType.APPLICATION_PROBLEM_JSON, response.headers.contentType)
        // Spring MVC's mapper is built by this builder, which registers the problem mix-in.
        val springMapper = Jackson2ObjectMapperBuilder.json().build<ObjectMapper>()
        assertIsTheContractBody(springMapper.readTree(springMapper.writeValueAsString(response.body)))
    }

    @Test
    fun `a controller's refusal is the same answer`() {
        MDC.put("requestId", "req-7")

        val response = refused(HttpStatus.FORBIDDEN, "TENANT_IDENTITY_MISSING", "The request carries no tenant identity.")

        assertEquals(MediaType.APPLICATION_PROBLEM_JSON, response.headers.contentType)
        assertEquals(problem(HttpStatus.FORBIDDEN, "TENANT_IDENTITY_MISSING", "The request carries no tenant identity."), response.body)
    }

    @Test
    fun `the request id is a dash outside a request`() {
        assertEquals("-", problem(HttpStatus.NOT_FOUND, "NOT_FOUND", "x").properties!!["request_id"])
    }
}
