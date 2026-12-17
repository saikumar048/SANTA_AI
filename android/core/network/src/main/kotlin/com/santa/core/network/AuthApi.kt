package com.santa.core.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.coroutines.executeAsync
import java.io.IOException
import javax.inject.Inject

@Serializable
data class DeviceTokens(
    @SerialName("access_token") val accessToken: String,
    @SerialName("refresh_token") val refreshToken: String,
    @SerialName("expires_in") val expiresInSeconds: Long,
) {
    override fun toString() = "DeviceTokens(redacted)"
}

sealed interface AuthResult {
    data class Success(val tokens: DeviceTokens) : AuthResult

    data object Rejected : AuthResult

    data object Throttled : AuthResult

    data object Unreachable : AuthResult

    /** Something answered, but not a SANTA backend, or not a healthy one. */
    data object Unexpected : AuthResult
}

@Serializable
private data class RegisterRequest(
    val grant: String,
    @SerialName("device_id") val deviceId: String,
    @SerialName("pairing_code") val pairingCode: String,
)

@Serializable
private data class RefreshRequest(
    val grant: String,
    @SerialName("refresh_token") val refreshToken: String,
)

/** POST /v1/auth/device. */
class AuthApi @Inject constructor(private val client: OkHttpClient) {
    suspend fun register(baseUrl: String, deviceId: String, pairingCode: String): AuthResult =
        post(baseUrl, protocolJson.encodeToString(RegisterRequest("register", deviceId, pairingCode)))

    suspend fun refresh(baseUrl: String, refreshToken: String): AuthResult =
        post(baseUrl, protocolJson.encodeToString(RefreshRequest("refresh", refreshToken)))

    private suspend fun post(baseUrl: String, body: String): AuthResult {
        val request = Request.Builder()
            .url("$baseUrl/v1/auth/device")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        return try {
            client.newCall(request).executeAsync().use { response ->
                when (response.code) {
                    200 -> {
                        val text = withContext(Dispatchers.IO) { response.body.string() }
                        AuthResult.Success(protocolJson.decodeFromString<DeviceTokens>(text))
                    }
                    401 -> AuthResult.Rejected
                    429 -> AuthResult.Throttled
                    else -> AuthResult.Unexpected
                }
            }
        } catch (_: IOException) {
            AuthResult.Unreachable
        } catch (_: SerializationException) {
            AuthResult.Unexpected
        }
    }
}
