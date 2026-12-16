package com.docintel.gateway.filter

import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.cloud.gateway.route.Route
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class UpstreamCallFilterTest {

    private fun route(uri: String): Route = Route.async().id("r").uri(URI.create(uri)).predicate { true }.build()

    @ParameterizedTest
    @CsvSource(
        "http://document-service:8081, document-service:8081",
        "http://localhost:8081/base, localhost:8081",
        "http://opa, opa:80",
        "https://idp.example, idp.example:443",
    )
    fun `names a backend's breaker after the host and port of its route URI`(uri: String, expected: String) {
        val name = UpstreamCallFilter.breakerName(route(uri))

        assertEquals(expected, name)
        assertNotEquals("opa", name)
    }
}
