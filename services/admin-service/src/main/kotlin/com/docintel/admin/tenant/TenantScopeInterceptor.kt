package com.docintel.admin.tenant

import com.docintel.admin.domain.TenantScopeDecision
import com.docintel.admin.domain.TenantScopePolicy
import com.docintel.admin.error.TenantScopeViolationException
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.stereotype.Component
import org.springframework.web.servlet.HandlerInterceptor
import org.springframework.web.servlet.HandlerMapping

/**
 * Service-side tenant scoping, behind OPA's identical rule at the gateway: any handler whose
 * path has a `{tenantId}` variable runs only if [TenantScopePolicy] allows the caller to act
 * on that tenant. Keying on the variable name, not on a list of routes, covers new endpoints
 * automatically; `TenantAuthorisationMatrixTest` fails if a tenant path names the variable
 * differently.
 *
 * Runs after handler mapping (so the path variables are resolved and decoded) and before the
 * request body is read. A denial is thrown, not written, so it goes through
 * [com.docintel.admin.error.GlobalExceptionHandler] like every other error.
 */
@Component
class TenantScopeInterceptor : HandlerInterceptor {

    override fun preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean {
        val target = pathVariables(request)[TENANT_ID_VARIABLE] ?: return true
        return when (TenantScopePolicy.check(TenantContextHolder.get().toCaller(), target)) {
            TenantScopeDecision.Allowed -> true
            TenantScopeDecision.OutsideCallerTenant -> throw TenantScopeViolationException(target)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun pathVariables(request: HttpServletRequest): Map<String, String> =
        request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE) as? Map<String, String> ?: emptyMap()

    companion object {
        const val TENANT_ID_VARIABLE = "tenantId"
    }
}
