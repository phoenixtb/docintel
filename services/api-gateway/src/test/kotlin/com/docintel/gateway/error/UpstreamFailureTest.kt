package com.docintel.gateway.error

import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.cloud.gateway.support.TimeoutException
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import java.io.IOException
import java.net.ConnectException
import java.net.UnknownHostException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UpstreamFailureTest {

    // NettyRoutingFilter's own response-timeout error.
    private val responseTimeout = ResponseStatusException(
        HttpStatus.GATEWAY_TIMEOUT, "Response took longer than timeout", TimeoutException("timeout")
    )

    @Test
    fun `classifies the routing filter's response timeout as TIMEOUT`() {
        assertEquals(UpstreamFailure.TIMEOUT, UpstreamFailure.classify(responseTimeout))
    }

    @Test
    fun `does not classify a 504 without the gateway's timeout cause`() {
        assertNull(UpstreamFailure.classify(ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT)))
    }

    @Test
    fun `classifies a refused connection or unknown host anywhere in the cause chain as UNREACHABLE`() {
        assertEquals(UpstreamFailure.UNREACHABLE, UpstreamFailure.classify(RuntimeException(ConnectException("refused"))))
        assertEquals(UpstreamFailure.UNREACHABLE, UpstreamFailure.classify(UnknownHostException("backend")))
    }

    @Test
    fun `classifies any other I-O failure as CONNECTION_LOST, which has no envelope of its own`() {
        assertEquals(UpstreamFailure.CONNECTION_LOST, UpstreamFailure.classify(IOException("Connection reset by peer")))
        assertNull(UpstreamFailure.CONNECTION_LOST.status)
    }

    @Test
    fun `does not classify an error unrelated to the connection`() {
        assertNull(UpstreamFailure.classify(IllegalArgumentException("bug")))
    }

    @ParameterizedTest
    @ValueSource(strings = ["GET", "HEAD", "DELETE", "OPTIONS"])
    fun `counts a response timeout of a request without a body against the backend`(method: String) {
        assertTrue(UpstreamFailure.countsAgainstBackend(UpstreamFailure.TIMEOUT, HttpMethod.valueOf(method)))
    }

    @ParameterizedTest
    @ValueSource(strings = ["POST", "PUT", "PATCH"])
    fun `never counts a response timeout of a request with a body against the backend`(method: String) {
        assertFalse(UpstreamFailure.countsAgainstBackend(UpstreamFailure.TIMEOUT, HttpMethod.valueOf(method)))
    }

    @ParameterizedTest
    @ValueSource(strings = ["GET", "POST", "PUT", "PATCH", "DELETE"])
    fun `counts connection failures against the backend whatever the method`(method: String) {
        val httpMethod = HttpMethod.valueOf(method)
        assertTrue(UpstreamFailure.countsAgainstBackend(UpstreamFailure.UNREACHABLE, httpMethod))
        assertTrue(UpstreamFailure.countsAgainstBackend(UpstreamFailure.CONNECTION_LOST, httpMethod))
    }

    @Test
    fun `never counts a call the open breaker refused`() {
        assertFalse(UpstreamFailure.countsAgainstBackend(UpstreamFailure.CIRCUIT_OPEN, HttpMethod.GET))
    }
}
