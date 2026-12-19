package com.docintel.gateway.session

import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.assertEquals

/** Sign-in returns the browser to a path of the web UI and to nothing else. */
class ReturnPathTest {

    @ParameterizedTest
    @ValueSource(strings = ["/", "/chat", "/documents?tab=mine&page=2", "/admin/tenants/acme#users", "/files/a%20b", "/a//b"])
    fun `keeps a path of the UI`(path: String) {
        assertEquals(path, ReturnPath.of(path))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "", "chat", "https://evil.test/", "//evil.test/x", "/\\evil.test", "/a\\b", "javascript:alert(1)",
            "/a\nSet-Cookie: x=1", "/a\u0000", "http:/evil.test",
            // Not valid in a Location header as they are; they once broke the redirect after sign-in.
            "/a b", "/%zz", "/a%", "/x\"y", "/a{b}", "/<x>", "/a|b", "/a^b", "/a`b", "/caf\u00e9",
        ]
    )
    fun `turns anything else into the start page`(target: String) {
        assertEquals("/", ReturnPath.of(target))
    }

    @ParameterizedTest
    @ValueSource(strings = ["/", "/chat", "/documents?tab=mine&page=2", "/files/a%20b", "/a b", "/%zz", "//evil.test"])
    fun `what it answers is always a location the redirect can be built from`(target: String) {
        val location = java.net.URI.create("http://ui.test" + ReturnPath.of(target))
        assertEquals("ui.test", location.host)
    }

    @org.junit.jupiter.api.Test
    fun `turns a missing or oversized target into the start page`() {
        assertEquals("/", ReturnPath.of(null))
        assertEquals("/", ReturnPath.of("/" + "a".repeat(600)))
    }
}
