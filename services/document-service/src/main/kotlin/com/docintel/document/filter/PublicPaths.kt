package com.docintel.document.filter

/** Paths served without an internal token: health probes, metrics, the OpenAPI export. */
object PublicPaths {
    private val PREFIXES = listOf("/actuator", "/v3/api-docs", "/swagger-ui")

    fun matches(path: String): Boolean = PREFIXES.any { path.startsWith(it) }
}
