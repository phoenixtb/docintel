package com.docintel.admin.support

import com.docintel.admin.filter.HmacUtils
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder

/** internal.gateway.secret in src/test/resources/application-test.yml. */
const val TEST_SECRET = "test-internal-secret"

/**
 * The headers the API gateway forwards for a user: identity from the validated JWT and the
 * gateway-form token over request id, tenant and user.
 */
fun MockHttpServletRequestBuilder.asGatewayUser(
    tenantId: String,
    role: String,
    userId: String = "user-caller",
    requestId: String = "req-1",
): MockHttpServletRequestBuilder =
    header("X-Request-Id", requestId)
        .header("X-Tenant-Id", tenantId)
        .header("X-User-Id", userId)
        .header("X-User-Role", role)
        .header("X-Internal-Service-Token", HmacUtils.compute("$requestId:$tenantId:$userId", TEST_SECRET))

/**
 * The headers another backend sends: the service-form token over the tenant alone, and an
 * optional role header, which the token does not cover.
 */
fun MockHttpServletRequestBuilder.asService(tenantId: String, role: String? = null): MockHttpServletRequestBuilder =
    header("X-Tenant-Id", tenantId)
        .header("X-Internal-Service-Token", HmacUtils.compute(":$tenantId:", TEST_SECRET))
        .apply { if (role != null) header("X-User-Role", role) }
