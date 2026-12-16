package com.docintel.admin.tenant

import com.docintel.admin.domain.PlatformAccessDecision
import com.docintel.admin.domain.PlatformAccessPolicy
import com.docintel.admin.error.PlatformAdminRequiredException
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.stereotype.Component
import org.springframework.web.method.HandlerMethod
import org.springframework.web.servlet.HandlerInterceptor

/**
 * Enforces [PlatformOnly]. Runs after handler mapping (so the handler is known) and before the
 * request body is read. A denial is thrown, not written, so it goes through
 * [com.docintel.admin.error.GlobalExceptionHandler] like every other error.
 */
@Component
class PlatformOnlyInterceptor : HandlerInterceptor {

    override fun preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean {
        if (handler !is HandlerMethod || !handler.hasMethodAnnotation(PlatformOnly::class.java)) return true
        return when (val decision = PlatformAccessPolicy.check(TenantContextHolder.get().toCaller())) {
            PlatformAccessDecision.Allowed -> true
            is PlatformAccessDecision.Denied -> throw PlatformAdminRequiredException(decision.reason)
        }
    }
}
