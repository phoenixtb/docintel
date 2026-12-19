package com.docintel.document.controller

import com.docintel.document.error.errorEnvelope
import com.docintel.document.filter.CallerKind
import com.docintel.document.filter.InternalAuthFilter
import com.docintel.document.service.DocumentService
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * Removal of everything this service holds for a tenant, for admin-service while it deletes
 * the tenant. Not under `/internal/documents`, which the gateway routes for users; and only a
 * service token issued by admin-service is accepted, so no user reaches it by any route.
 */
@RestController
@RequestMapping("/internal/tenant-data")
class TenantDataController(private val documentService: DocumentService) {

    /**
     * Queues every document of the token's tenant for deletion and answers how many document
     * rows remain. At 0 the tenant's data sources are gone too. Safe to repeat.
     */
    @DeleteMapping
    fun purge(
        @RequestHeader("X-Tenant-Id") tenantId: String,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        val fromAdminService =
            request.getAttribute(InternalAuthFilter.CALLER_KIND_ATTRIBUTE) == CallerKind.SERVICE &&
                request.getAttribute(InternalAuthFilter.CALLER_SERVICE_ATTRIBUTE) == ADMIN_SERVICE
        if (!fromAdminService) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(errorEnvelope(SERVICE_CALLER_REQUIRED, "Only admin-service may call this route."))
        }
        val remaining = documentService.purgeTenant(tenantId)
        return ResponseEntity.ok(mapOf("tenant_id" to tenantId, "documents_remaining" to remaining))
    }

    companion object {
        const val SERVICE_CALLER_REQUIRED = "SERVICE_CALLER_REQUIRED"
        private const val ADMIN_SERVICE = "admin-service"
    }
}
