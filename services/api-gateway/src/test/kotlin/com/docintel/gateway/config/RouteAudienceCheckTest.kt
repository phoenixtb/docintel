package com.docintel.gateway.config

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.cloud.gateway.config.GatewayProperties
import org.springframework.cloud.gateway.route.RouteDefinition
import java.net.URI
import kotlin.test.assertContains
import kotlin.test.assertFalse

class RouteAudienceCheckTest {

    private fun route(id: String, audience: Any?) = RouteDefinition().apply {
        this.id = id
        uri = URI("http://backend:1")
        if (audience != null) metadata["audience"] = audience
    }

    private fun check(vararg routes: RouteDefinition) =
        RouteAudienceCheck(GatewayProperties().apply { this.routes = routes.toMutableList() })
            .afterSingletonsInstantiated()

    @Test
    fun `starts when every route names a backend`() {
        check(route("documents", "document-service"), route("query", "rag-service"))
    }

    @Test
    fun `stops startup and names the routes without an audience or with an unknown one`() {
        val failure = assertThrows<IllegalStateException> {
            check(
                route("documents", "document-service"),
                route("no-audience", null),
                route("typo", "documents-service"),
                route("not-a-string", 7),
            )
        }

        val message = failure.message.orEmpty()
        assertContains(message, "no-audience")
        assertContains(message, "typo")
        assertContains(message, "not-a-string")
        assertFalse(message.contains("[documents"), message)
    }
}
