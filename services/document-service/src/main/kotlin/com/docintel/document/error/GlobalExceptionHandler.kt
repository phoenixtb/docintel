package com.docintel.document.error

import com.fasterxml.jackson.databind.JsonMappingException
import org.hibernate.exception.ConstraintViolationException
import org.slf4j.LoggerFactory
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.HttpMediaTypeNotSupportedException
import org.springframework.web.HttpRequestMethodNotSupportedException
import org.springframework.web.bind.MissingServletRequestParameterException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.servlet.resource.NoResourceFoundException
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException
import org.springframework.web.multipart.MaxUploadSizeExceededException
import org.springframework.web.multipart.support.MissingServletRequestPartException
import org.springframework.http.ProblemDetail

/**
 * Turns every uncaught exception into a problem document ([problem]), replacing Spring
 * Boot's default /error body ({"timestamp","status","error","path"}). Controllers that already return a
 * deliberate error ResponseEntity (e.g. 404 on a caught IllegalArgumentException)
 * are unaffected — this only catches what would otherwise propagate to Boot's
 * default handler.
 */
@RestControllerAdvice
class GlobalExceptionHandler {

    private val log = LoggerFactory.getLogger(javaClass)

    private companion object {
        val TENANT_NOT_FOUND = Triple(HttpStatus.NOT_FOUND, "TENANT_NOT_FOUND", "The tenant does not exist.")

        /** Constraint name (V1 baseline, as PostgreSQL named them) → status, code, message. */
        val CONSTRAINT_ERRORS: Map<String?, Triple<HttpStatus, String, String>> = mapOf(
            "documents_tenant_id_fkey" to TENANT_NOT_FOUND,
            "data_sources_tenant_id_fkey" to TENANT_NOT_FOUND,
            "chunks_tenant_id_fkey" to TENANT_NOT_FOUND,
            "documents_data_source_id_fkey" to
                Triple(HttpStatus.NOT_FOUND, "DATA_SOURCE_NOT_FOUND", "The data source does not exist."),
            "chunks_document_id_fkey" to
                Triple(HttpStatus.NOT_FOUND, "DOCUMENT_NOT_FOUND", "The document does not exist."),
            // The id comes from the content hash: two uploads of the same bytes raced to insert
            // it, or the caller named a hash whose document it cannot see. The message does not
            // say which, and does not invite a retry that could never succeed.
            "documents_pkey" to
                Triple(HttpStatus.CONFLICT, "DOCUMENT_CONFLICT", "A document with this content already exists or is being created."),
        )
    }

    @ExceptionHandler(MaxUploadSizeExceededException::class)
    fun handleUploadTooLarge(e: MaxUploadSizeExceededException): ResponseEntity<ProblemDetail> =
        problemResponse(HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE", "Upload exceeds the maximum allowed size.")

    // A request the framework could not bind to a handler's parameters is the caller's error.
    // Each cause has its own handler; the messages name the parameter and never repeat the value
    // sent or the framework's text. Each refusal is logged at WARN with the cause's class and the
    // names involved, never the value: the caller may be another service whose request shape
    // drifted, and that must not pass unseen.

    @ExceptionHandler(MethodArgumentTypeMismatchException::class)
    fun handleBadParameter(e: MethodArgumentTypeMismatchException): ResponseEntity<ProblemDetail> {
        log.warn("Refused 400 MALFORMED_REQUEST: parameter '{}' is not a {}", e.name, e.requiredType?.simpleName)
        return malformed("Parameter '${e.name}' has a value of the wrong form.")
    }

    @ExceptionHandler(MissingServletRequestParameterException::class)
    fun handleMissingParameter(e: MissingServletRequestParameterException): ResponseEntity<ProblemDetail> {
        log.warn("Refused 400 MALFORMED_REQUEST: parameter '{}' is missing", e.parameterName)
        return malformed("Required parameter '${e.parameterName}' is missing.")
    }

    @ExceptionHandler(MissingServletRequestPartException::class)
    fun handleMissingPart(e: MissingServletRequestPartException): ResponseEntity<ProblemDetail> {
        log.warn("Refused 400 MALFORMED_REQUEST: part '{}' is missing", e.requestPartName)
        return malformed("Required part '${e.requestPartName}' is missing.")
    }

    /**
     * The log names the cause's class and, for a body Jackson could not map, the path of the
     * field it stopped at: field names of this service's DTOs, not what the caller sent.
     */
    @ExceptionHandler(HttpMessageNotReadableException::class)
    fun handleUnreadableBody(e: HttpMessageNotReadableException): ResponseEntity<ProblemDetail> {
        val cause = e.cause
        val field = (cause as? JsonMappingException)?.path
            ?.joinToString(".") { it.fieldName ?: "[${it.index}]" }?.ifEmpty { null }
        log.warn("Refused 400 MALFORMED_REQUEST: body not readable ({}), field {}", (cause ?: e).javaClass.simpleName, field ?: "-")
        return malformed("Request body is missing, not JSON, or has a field of the wrong form.")
    }

    @ExceptionHandler(UnsupportedSortException::class)
    fun handleUnsupportedSort(e: UnsupportedSortException): ResponseEntity<ProblemDetail> {
        log.warn("Refused 400 MALFORMED_REQUEST: sort by a field that is not sortable")
        return malformed("Sorting is supported by: ${e.supported.sorted().joinToString(", ")}.")
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException::class)
    fun handleUnsupportedMediaType(e: HttpMediaTypeNotSupportedException): ResponseEntity<ProblemDetail> {
        log.warn("Refused 415 UNSUPPORTED_MEDIA_TYPE")
        return problemResponse(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_MEDIA_TYPE", "The Content-Type of the request is not one this operation accepts.")
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException::class)
    fun handleMethodNotAllowed(e: HttpRequestMethodNotSupportedException): ResponseEntity<ProblemDetail> {
        log.warn("Refused 405 METHOD_NOT_ALLOWED")
        val response = ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).contentType(MediaType.APPLICATION_PROBLEM_JSON)
        e.supportedHttpMethods?.let { response.allow(*it.toTypedArray()) }
        return response.body(problem(HttpStatus.METHOD_NOT_ALLOWED, "METHOD_NOT_ALLOWED", "The method is not supported for this path."))
    }

    private fun malformed(message: String): ResponseEntity<ProblemDetail> =
        problemResponse(HttpStatus.BAD_REQUEST, "MALFORMED_REQUEST", message)

    /** A refusal a controller decided on: the status and code are its own. */
    @ExceptionHandler(RefusedException::class)
    fun handleRefused(e: RefusedException): ResponseEntity<ProblemDetail> =
        problemResponse(e.status, e.code, e.message!!)

    /** No handler and no static resource at the path: the caller's mistake, not a defect. */
    @ExceptionHandler(NoResourceFoundException::class)
    fun handleUnknownPath(e: NoResourceFoundException): ResponseEntity<ProblemDetail> =
        problemResponse(HttpStatus.NOT_FOUND, "NOT_FOUND", "Nothing is served at this path.")

    @ExceptionHandler(NoSuchElementException::class)
    fun handleNotFound(e: NoSuchElementException): ResponseEntity<ProblemDetail> =
        problemResponse(HttpStatus.NOT_FOUND, "NOT_FOUND", e.message ?: "Resource not found.")

    /**
     * A constraint the database refused, mapped by the constraint's name: each names one cause
     * the caller can act on. Any other integrity violation is a defect and stays a 500.
     */
    @ExceptionHandler(DataIntegrityViolationException::class)
    fun handleIntegrityViolation(e: DataIntegrityViolationException): ResponseEntity<ProblemDetail> {
        val constraint = generateSequence<Throwable>(e) { it.cause }
            .filterIsInstance<ConstraintViolationException>().firstOrNull()?.constraintName
        val (status, code, message) = CONSTRAINT_ERRORS[constraint] ?: return handleUnexpected(e)
        log.info("Refused by constraint {}: {} {}", constraint, status.value(), code)
        return problemResponse(status, code, message)
    }

    /** Two requests changed the same document; the later one did not overwrite the earlier. */
    @ExceptionHandler(OptimisticLockingFailureException::class)
    fun handleConcurrentChange(e: OptimisticLockingFailureException): ResponseEntity<ProblemDetail> =
        problemResponse(HttpStatus.CONFLICT, "DOCUMENT_CONFLICT", "The document was changed by another request. Retry.")

    @ExceptionHandler(Exception::class)
    fun handleUnexpected(e: Exception): ResponseEntity<ProblemDetail> {
        log.error("Unhandled exception", e)
        return problemResponse(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "Internal server error.")
    }
}

/** A list was asked for in the order of a field it is not offered in. */
class UnsupportedSortException(val supported: Set<String>) : RuntimeException("unsupported sort field")
