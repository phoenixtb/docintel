package com.docintel.admin.tenant

import com.docintel.admin.domain.CallerKind
import com.docintel.admin.filter.FilterOrder
import com.docintel.admin.filter.InternalAuthFilter
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.FilterChain
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.core.annotation.AnnotationUtils
import org.springframework.core.annotation.Order
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TenantContextFilterTest {

    private val filter = TenantContextFilter(ObjectMapper())

    /** Runs the filter; returns the response and the context the next filter saw (null if not called). */
    private fun run(request: MockHttpServletRequest): Pair<MockHttpServletResponse, TenantContext?> {
        val response = MockHttpServletResponse()
        var seen: TenantContext? = null
        filter.doFilter(request, response, FilterChain { _, _ -> seen = TenantContextHolder.get() })
        return response to seen
    }

    private fun authenticated(kind: CallerKind, path: String = "/internal/cache/stats") =
        MockHttpServletRequest("GET", path).apply { setAttribute(InternalAuthFilter.CALLER_KIND_ATTRIBUTE, kind) }

    @Test
    fun `builds the context of an authenticated request from its identity headers`() {
        val request = authenticated(CallerKind.GATEWAY).apply {
            addHeader("X-Tenant-Id", "tenant-a")
            addHeader("X-User-Role", "tenant_admin")
            addHeader("X-User-Id", "user-1")
        }

        val (response, seen) = run(request)

        assertEquals(200, response.status)
        assertEquals(TenantContext("tenant-a", "tenant_admin", "user-1", CallerKind.GATEWAY), seen)
    }

    @Test
    fun `a missing role header is the least privileged role`() {
        val request = authenticated(CallerKind.SERVICE).apply { addHeader("X-Tenant-Id", "tenant-a") }

        val (_, seen) = run(request)

        assertEquals(TenantContext("tenant-a", "tenant_user", "", CallerKind.SERVICE), seen)
    }

    @Test
    fun `refuses a request without a tenant header and never reaches the handler`() {
        val (response, seen) = run(authenticated(CallerKind.GATEWAY))

        assertEquals(403, response.status)
        assertTrue(response.contentAsString.contains("\"code\":\"TENANT_IDENTITY_MISSING\""), response.contentAsString)
        assertNull(seen)
    }

    @ParameterizedTest(name = "X-Tenant-Id = \"{0}\"")
    @ValueSource(strings = ["", " ", "\t"])
    fun `refuses a request whose tenant header is blank`(blank: String) {
        val request = authenticated(CallerKind.SERVICE).apply { addHeader("X-Tenant-Id", blank) }

        val (response, seen) = run(request)

        assertEquals(403, response.status)
        assertTrue(response.contentAsString.contains("\"code\":\"TENANT_IDENTITY_MISSING\""), response.contentAsString)
        assertNull(seen)
    }

    @Test
    fun `refuses a request that was not authenticated, whatever its headers say`() {
        val request = MockHttpServletRequest("GET", "/internal/cache/stats").apply { addHeader("X-Tenant-Id", "tenant-a") }

        val (response, seen) = run(request)

        assertEquals(403, response.status)
        assertTrue(response.contentAsString.contains("\"code\":\"FORBIDDEN\""), response.contentAsString)
        assertNull(seen)
    }

    @Test
    fun `public paths pass without a tenant and without a request context`() {
        val (response, seen) = run(MockHttpServletRequest("GET", "/actuator/health"))

        assertEquals(200, response.status)
        assertEquals(TenantContextHolder.NO_REQUEST, seen)
    }

    @Test
    fun `the context is cleared once the request is done`() {
        run(authenticated(CallerKind.GATEWAY).apply { addHeader("X-Tenant-Id", "tenant-a") })

        assertEquals(TenantContextHolder.NO_REQUEST, TenantContextHolder.get())
    }

    @Test
    fun `authentication is ordered strictly before the tenant context`() {
        val auth = AnnotationUtils.findAnnotation(InternalAuthFilter::class.java, Order::class.java)!!.value
        val tenant = AnnotationUtils.findAnnotation(TenantContextFilter::class.java, Order::class.java)!!.value

        assertEquals(FilterOrder.INTERNAL_AUTH, auth)
        assertEquals(FilterOrder.TENANT_CONTEXT, tenant)
        assertTrue(auth < tenant)
    }
}
