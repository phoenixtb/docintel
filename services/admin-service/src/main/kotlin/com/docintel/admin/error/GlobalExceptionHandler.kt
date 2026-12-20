package com.docintel.admin.error

import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.HttpMediaTypeNotSupportedException
import org.springframework.web.HttpRequestMethodNotSupportedException
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.MissingRequestHeaderException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.servlet.resource.NoResourceFoundException
import org.springframework.http.ProblemDetail

/**
 * Turns every uncaught exception into a problem document ([problem]), replacing Spring
 * Boot's default /error body ({"timestamp","status","error","path"}).
 */
@RestControllerAdvice
class GlobalExceptionHandler {

    private val log = LoggerFactory.getLogger(javaClass)

    /** A refusal a controller decided on: the status and code are its own. */
    @ExceptionHandler(RefusedException::class)
    fun handleRefused(e: RefusedException): ResponseEntity<ProblemDetail> =
        problemResponse(e.status, e.code, e.message!!)

    /** No handler and no static resource at the path: the caller's mistake, not a defect. */
    @ExceptionHandler(NoResourceFoundException::class)
    fun handleUnknownPath(e: NoResourceFoundException): ResponseEntity<ProblemDetail> =
        problemResponse(HttpStatus.NOT_FOUND, "NOT_FOUND", "Nothing is served at this path.")

    @ExceptionHandler(HttpMediaTypeNotSupportedException::class)
    fun handleUnsupportedMediaType(e: HttpMediaTypeNotSupportedException): ResponseEntity<ProblemDetail> =
        problemResponse(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_MEDIA_TYPE", "The Content-Type of the request is not one this operation accepts.")

    @ExceptionHandler(HttpRequestMethodNotSupportedException::class)
    fun handleMethodNotAllowed(e: HttpRequestMethodNotSupportedException): ResponseEntity<ProblemDetail> {
        val response = ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).contentType(MediaType.APPLICATION_PROBLEM_JSON)
        e.supportedHttpMethods?.let { response.allow(*it.toTypedArray()) }
        return response.body(problem(HttpStatus.METHOD_NOT_ALLOWED, "METHOD_NOT_ALLOWED", "The method is not supported for this path."))
    }

    @ExceptionHandler(NoSuchElementException::class)
    fun handleNotFound(e: NoSuchElementException): ResponseEntity<ProblemDetail> =
        problemResponse(HttpStatus.NOT_FOUND, "NOT_FOUND", e.message ?: "Resource not found.")

    @ExceptionHandler(PlatformAdminRequiredException::class)
    fun handlePlatformAdminRequired(e: PlatformAdminRequiredException): ResponseEntity<ProblemDetail> {
        log.warn("Platform operation refused: reason={}", e.reason)
        return problemResponse(HttpStatus.FORBIDDEN, "PLATFORM_ADMIN_REQUIRED", e.message!!)
    }

    @ExceptionHandler(TenantScopeViolationException::class)
    fun handleTenantScope(e: TenantScopeViolationException): ResponseEntity<ProblemDetail> {
        log.warn("Tenant scope violation: target tenant={}", e.targetTenant)
        return problemResponse(HttpStatus.FORBIDDEN, "TENANT_SCOPE_VIOLATION", e.message!!)
    }

    @ExceptionHandler(RoleAssignmentForbiddenException::class)
    fun handleRoleAssignment(e: RoleAssignmentForbiddenException): ResponseEntity<ProblemDetail> {
        log.warn("Role assignment denied: reason={}", e.reason)
        return problemResponse(HttpStatus.FORBIDDEN, "ROLE_ASSIGNMENT_FORBIDDEN", e.message!!)
    }

    @ExceptionHandler(UnknownRoleException::class)
    fun handleUnknownRole(e: UnknownRoleException): ResponseEntity<ProblemDetail> =
        problemResponse(HttpStatus.BAD_REQUEST, "UNKNOWN_ROLE", e.message!!)

    /**
     * A request body that failed its `@Valid` constraints. The message lists the fields and
     * the constraint messages, which are written in the DTOs and say nothing about the server.
     */
    @ExceptionHandler(MethodArgumentNotValidException::class)
    fun handleInvalidBody(e: MethodArgumentNotValidException): ResponseEntity<ProblemDetail> {
        val problems = (
            e.bindingResult.fieldErrors.map { "${it.field}: ${it.defaultMessage}" } +
                e.bindingResult.globalErrors.map { "${it.objectName}: ${it.defaultMessage}" }
            ).sorted().joinToString("; ")
        return problemResponse(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", problems)
    }

    @ExceptionHandler(HttpMessageNotReadableException::class)
    fun handleUnreadableBody(e: HttpMessageNotReadableException): ResponseEntity<ProblemDetail> =
        problemResponse(HttpStatus.BAD_REQUEST, "MALFORMED_REQUEST", "Request body is missing, not JSON, or lacks a required field.")

    /**
     * A route that acts for a user (`/users/me/...`) reads X-User-Id, which exists only for a
     * caller with a user in its verified identity: a service caller, or a machine token without
     * a subject, has none.
     */
    @ExceptionHandler(MissingRequestHeaderException::class)
    fun handleMissingHeader(e: MissingRequestHeaderException): ResponseEntity<ProblemDetail> =
        if (e.headerName.equals("X-User-Id", ignoreCase = true)) {
            log.warn("Request refused: the route acts for a user and the caller has none")
            problemResponse(HttpStatus.FORBIDDEN, "USER_IDENTITY_MISSING", "This operation acts for a user; the caller has none.")
        } else {
            problemResponse(HttpStatus.BAD_REQUEST, "MALFORMED_REQUEST", "Required header ${e.headerName} is missing.")
        }

    @ExceptionHandler(IdentityProviderException::class)
    fun handleIdentityProvider(e: IdentityProviderException): ResponseEntity<ProblemDetail> {
        log.error("Identity provider call failed: {}", e.message, e.cause)
        return problemResponse(HttpStatus.BAD_GATEWAY, "IDENTITY_PROVIDER_ERROR", "The identity provider could not complete the request.")
    }

    @ExceptionHandler(TenantOrganisationNotFoundException::class)
    fun handleTenantOrganisationNotFound(e: TenantOrganisationNotFoundException): ResponseEntity<ProblemDetail> {
        log.warn("No identity-provider organisation for tenant={}", e.tenantId)
        return problemResponse(HttpStatus.NOT_FOUND, "TENANT_ORG_NOT_FOUND", e.message!!)
    }

    @ExceptionHandler(TenantUserNotFoundException::class)
    fun handleTenantUserNotFound(e: TenantUserNotFoundException): ResponseEntity<ProblemDetail> =
        problemResponse(HttpStatus.NOT_FOUND, "TENANT_USER_NOT_FOUND", e.message!!)

    @ExceptionHandler(TenantNotFoundException::class)
    fun handleTenantNotFound(e: TenantNotFoundException): ResponseEntity<ProblemDetail> =
        problemResponse(HttpStatus.NOT_FOUND, "TENANT_NOT_FOUND", e.message!!)

    @ExceptionHandler(TenantAlreadyExistsException::class)
    fun handleTenantAlreadyExists(e: TenantAlreadyExistsException): ResponseEntity<ProblemDetail> =
        problemResponse(HttpStatus.CONFLICT, "TENANT_ALREADY_EXISTS", e.message!!)

    @ExceptionHandler(TenantIdRetiredException::class)
    fun handleTenantIdRetired(e: TenantIdRetiredException): ResponseEntity<ProblemDetail> {
        log.warn("Refused to create tenant={}: the id belonged to a deleted tenant", e.tenantId)
        return problemResponse(HttpStatus.CONFLICT, "TENANT_ID_RETIRED", e.message!!)
    }

    @ExceptionHandler(RoleGrantInactiveException::class)
    fun handleRoleGrantInactive(e: RoleGrantInactiveException): ResponseEntity<ProblemDetail> =
        problemResponse(HttpStatus.CONFLICT, "ROLE_GRANT_INACTIVE", e.message!!)

    @ExceptionHandler(ProtectedTenantException::class)
    fun handleProtectedTenant(e: ProtectedTenantException): ResponseEntity<ProblemDetail> {
        log.warn("Refused to delete protected tenant={}", e.tenantId)
        return problemResponse(HttpStatus.CONFLICT, "TENANT_PROTECTED", e.message!!)
    }

    @ExceptionHandler(TenantOrganisationConflictException::class)
    fun handleTenantOrganisationConflict(e: TenantOrganisationConflictException): ResponseEntity<ProblemDetail> {
        log.warn("Refused to adopt an existing identity-provider organisation for tenant={}", e.tenantId)
        return problemResponse(HttpStatus.CONFLICT, "TENANT_ORG_CONFLICT", e.message!!)
    }

    @ExceptionHandler(TenantOrganisationProtectedException::class)
    fun handleTenantOrganisationProtected(e: TenantOrganisationProtectedException): ResponseEntity<ProblemDetail> {
        log.warn("Refused to deactivate a non-tenant identity-provider organisation for tenant={}", e.tenantId)
        return problemResponse(HttpStatus.CONFLICT, "TENANT_ORG_PROTECTED", e.message!!)
    }

    @ExceptionHandler(Exception::class)
    fun handleUnexpected(e: Exception): ResponseEntity<ProblemDetail> {
        log.error("Unhandled exception", e)
        return problemResponse(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "Internal server error.")
    }
}
