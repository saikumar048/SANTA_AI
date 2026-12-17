package com.santa.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class BackendUrlTest {
    @Test
    fun `normalizes whitespace, case and trailing slash`() {
        assertEquals(
            BackendUrlResult.Valid("https://santa.example:8443"),
            parseBackendUrl("  HTTPS://santa.example:8443/ ", allowCleartext = false),
        )
    }

    @Test
    fun `http needs a debug build`() {
        val url = "http://10.0.2.2:8000"
        assertEquals(BackendUrlResult.Valid(url), parseBackendUrl(url, allowCleartext = true))
        assertEquals(BackendUrlResult.CleartextNotAllowed, parseBackendUrl(url, allowCleartext = false))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "", "10.0.2.2:8000", "ftp://host", "https://", "https://host/path", "https://host?x=1",
            "https://user:pass@host", "https://host:99999", "https://a b",
        ],
    )
    fun `rejects anything that is not a plain origin`(input: String) {
        assertEquals(BackendUrlResult.Malformed, parseBackendUrl(input, allowCleartext = true))
    }
}
