package com.docintel.admin.filter

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.MDC
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter
import java.util.UUID

@Component("docintelRequestContextFilter")
@Order(FilterOrder.REQUEST_CONTEXT)
class RequestContextFilter : OncePerRequestFilter() {

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        val requestId = request.getHeader("X-Request-Id")?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString()

        MDC.put("requestId", requestId)
        // Tenant and user are unknown until InternalAuthFilter has verified them; it fills them in.
        MDC.put("tenantId",  "-")
        MDC.put("userId",    "-")

        response.setHeader("X-Request-Id", requestId)

        try {
            filterChain.doFilter(request, response)
        } finally {
            MDC.remove("requestId")
            MDC.remove("tenantId")
            MDC.remove("userId")
        }
    }
}
