package com.docintel.admin.error

import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.MissingRequestHeaderException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice

/**
 * Standardizes every uncaught exception into the {"error": {code, message, request_id}}
 * envelope, replacing Spring Boot's default whitebox /error body
 * ({"timestamp","status","error","path"}).
 */
@RestControllerAdvice
class GlobalExceptionHandler {

    private val log = LoggerFactory.getLogger(javaClass)

    @ExceptionHandler(NoSuchElementException::class)
    fun handleNotFound(e: NoSuchElementException): ResponseEntity<ErrorEnvelope> =
        ResponseEntity.status(HttpStatus.NOT_FOUND)
            .body(errorEnvelope("NOT_FOUND", e.message ?: "Resource not found."))

    @ExceptionHandler(PlatformAdminRequiredException::class)
    fun handlePlatformAdminRequired(e: PlatformAdminRequiredException): ResponseEntity<ErrorEnvelope> {
        log.warn("Platform operation refused: reason={}", e.reason)
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
            .body(errorEnvelope("PLATFORM_ADMIN_REQUIRED", e.message!!))
    }

    @ExceptionHandler(TenantScopeViolationException::class)
    fun handleTenantScope(e: TenantScopeViolationException): ResponseEntity<ErrorEnvelope> {
        log.warn("Tenant scope violation: target tenant={}", e.targetTenant)
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
            .body(errorEnvelope("TENANT_SCOPE_VIOLATION", e.message!!))
    }

    @ExceptionHandler(RoleAssignmentForbiddenException::class)
    fun handleRoleAssignment(e: RoleAssignmentForbiddenException): ResponseEntity<ErrorEnvelope> {
        log.warn("Role assignment denied: reason={}", e.reason)
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
            .body(errorEnvelope("ROLE_ASSIGNMENT_FORBIDDEN", e.message!!))
    }

    @ExceptionHandler(UnknownRoleException::class)
    fun handleUnknownRole(e: UnknownRoleException): ResponseEntity<ErrorEnvelope> =
        ResponseEntity.status(HttpStatus.BAD_REQUEST)
            .body(errorEnvelope("UNKNOWN_ROLE", e.message!!))

    /**
     * A request body that failed its `@Valid` constraints. The message lists the fields and
     * the constraint messages, which are written in the DTOs and say nothing about the server.
     */
    @ExceptionHandler(MethodArgumentNotValidException::class)
    fun handleInvalidBody(e: MethodArgumentNotValidException): ResponseEntity<ErrorEnvelope> {
        val problems = (
            e.bindingResult.fieldErrors.map { "${it.field}: ${it.defaultMessage}" } +
                e.bindingResult.globalErrors.map { "${it.objectName}: ${it.defaultMessage}" }
            ).sorted().joinToString("; ")
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(errorEnvelope("VALIDATION_FAILED", problems))
    }

    @ExceptionHandler(HttpMessageNotReadableException::class)
    fun handleUnreadableBody(e: HttpMessageNotReadableException): ResponseEntity<ErrorEnvelope> =
        ResponseEntity.status(HttpStatus.BAD_REQUEST)
            .body(errorEnvelope("MALFORMED_REQUEST", "Request body is missing, not JSON, or lacks a required field."))

    /**
     * A route that acts for a user (`/users/me/...`) reads X-User-Id, which exists only for a
     * caller with a user in its verified identity: a service caller, or a machine token without
     * a subject, has none.
     */
    @ExceptionHandler(MissingRequestHeaderException::class)
    fun handleMissingHeader(e: MissingRequestHeaderException): ResponseEntity<ErrorEnvelope> =
        if (e.headerName.equals("X-User-Id", ignoreCase = true)) {
            log.warn("Request refused: the route acts for a user and the caller has none")
            ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(errorEnvelope("USER_IDENTITY_MISSING", "This operation acts for a user; the caller has none."))
        } else {
            ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(errorEnvelope("MALFORMED_REQUEST", "Required header ${e.headerName} is missing."))
        }

    @ExceptionHandler(IdentityProviderException::class)
    fun handleIdentityProvider(e: IdentityProviderException): ResponseEntity<ErrorEnvelope> {
        log.error("Identity provider call failed: {}", e.message, e.cause)
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
            .body(errorEnvelope("IDENTITY_PROVIDER_ERROR", "The identity provider could not complete the request."))
    }

    @ExceptionHandler(TenantOrganisationNotFoundException::class)
    fun handleTenantOrganisationNotFound(e: TenantOrganisationNotFoundException): ResponseEntity<ErrorEnvelope> {
        log.warn("No identity-provider organisation for tenant={}", e.tenantId)
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
            .body(errorEnvelope("TENANT_ORG_NOT_FOUND", e.message!!))
    }

    @ExceptionHandler(TenantUserNotFoundException::class)
    fun handleTenantUserNotFound(e: TenantUserNotFoundException): ResponseEntity<ErrorEnvelope> =
        ResponseEntity.status(HttpStatus.NOT_FOUND)
            .body(errorEnvelope("TENANT_USER_NOT_FOUND", e.message!!))

    @ExceptionHandler(TenantNotFoundException::class)
    fun handleTenantNotFound(e: TenantNotFoundException): ResponseEntity<ErrorEnvelope> =
        ResponseEntity.status(HttpStatus.NOT_FOUND)
            .body(errorEnvelope("TENANT_NOT_FOUND", e.message!!))

    @ExceptionHandler(TenantAlreadyExistsException::class)
    fun handleTenantAlreadyExists(e: TenantAlreadyExistsException): ResponseEntity<ErrorEnvelope> =
        ResponseEntity.status(HttpStatus.CONFLICT)
            .body(errorEnvelope("TENANT_ALREADY_EXISTS", e.message!!))

    @ExceptionHandler(TenantIdRetiredException::class)
    fun handleTenantIdRetired(e: TenantIdRetiredException): ResponseEntity<ErrorEnvelope> {
        log.warn("Refused to create tenant={}: the id belonged to a deleted tenant", e.tenantId)
        return ResponseEntity.status(HttpStatus.CONFLICT)
            .body(errorEnvelope("TENANT_ID_RETIRED", e.message!!))
    }

    @ExceptionHandler(RoleGrantInactiveException::class)
    fun handleRoleGrantInactive(e: RoleGrantInactiveException): ResponseEntity<ErrorEnvelope> =
        ResponseEntity.status(HttpStatus.CONFLICT)
            .body(errorEnvelope("ROLE_GRANT_INACTIVE", e.message!!))

    @ExceptionHandler(ProtectedTenantException::class)
    fun handleProtectedTenant(e: ProtectedTenantException): ResponseEntity<ErrorEnvelope> {
        log.warn("Refused to delete protected tenant={}", e.tenantId)
        return ResponseEntity.status(HttpStatus.CONFLICT)
            .body(errorEnvelope("TENANT_PROTECTED", e.message!!))
    }

    @ExceptionHandler(TenantOrganisationConflictException::class)
    fun handleTenantOrganisationConflict(e: TenantOrganisationConflictException): ResponseEntity<ErrorEnvelope> {
        log.warn("Refused to adopt an existing identity-provider organisation for tenant={}", e.tenantId)
        return ResponseEntity.status(HttpStatus.CONFLICT)
            .body(errorEnvelope("TENANT_ORG_CONFLICT", e.message!!))
    }

    @ExceptionHandler(TenantOrganisationProtectedException::class)
    fun handleTenantOrganisationProtected(e: TenantOrganisationProtectedException): ResponseEntity<ErrorEnvelope> {
        log.warn("Refused to deactivate a non-tenant identity-provider organisation for tenant={}", e.tenantId)
        return ResponseEntity.status(HttpStatus.CONFLICT)
            .body(errorEnvelope("TENANT_ORG_PROTECTED", e.message!!))
    }

    @ExceptionHandler(Exception::class)
    fun handleUnexpected(e: Exception): ResponseEntity<ErrorEnvelope> {
        log.error("Unhandled exception", e)
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
            .body(errorEnvelope("INTERNAL_ERROR", "Internal server error."))
    }
}
