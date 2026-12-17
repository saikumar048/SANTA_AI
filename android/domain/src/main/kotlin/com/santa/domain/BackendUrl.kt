package com.santa.domain

import java.net.URI
import java.net.URISyntaxException

sealed interface BackendUrlResult {
    data class Valid(val url: String) : BackendUrlResult

    data object Malformed : BackendUrlResult

    data object CleartextNotAllowed : BackendUrlResult
}

/** Reduces user input to `scheme://host[:port]`. Plain http is accepted only in debug builds. */
fun parseBackendUrl(input: String, allowCleartext: Boolean): BackendUrlResult {
    val uri = try {
        URI(input.trim().trimEnd('/'))
    } catch (_: URISyntaxException) {
        return BackendUrlResult.Malformed
    }
    val scheme = uri.scheme?.lowercase()
    val extras = listOf(uri.rawUserInfo, uri.rawQuery, uri.rawFragment, uri.rawPath?.ifEmpty { null })
    return when {
        scheme !in setOf("http", "https") || uri.host.isNullOrEmpty() -> BackendUrlResult.Malformed
        extras.any { it != null } || uri.port > 65_535 -> BackendUrlResult.Malformed
        scheme == "http" && !allowCleartext -> BackendUrlResult.CleartextNotAllowed
        else -> BackendUrlResult.Valid("$scheme://${uri.host}" + if (uri.port == -1) "" else ":${uri.port}")
    }
}
