package io.github.kimlca.intercomunlock.ring

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Base URLs, overridable for tests. */
class RingEndpoints(
    val oauthTokenUrl: HttpUrl = "https://oauth.ring.com/oauth/token".toHttpUrl(),
    val apiBaseUrl: HttpUrl = "https://api.ring.com/".toHttpUrl(),
)

/**
 * The only place that talks to Ring's (unofficial) API. If Ring changes something, fix it here.
 *
 * Request formats follow `ring-client-api` (dgreif/ring, `rest-client.ts` / `ring-intercom.ts`)
 * and `python-ring-doorbell` (`auth.py` / `other.py`), checked against both in December 2026.
 *
 * This class is stateless: it does **not** store or refresh tokens. Token storage, the refresh
 * mutex and the retry-once-on-401 rule live on the watch.
 *
 * Nothing here logs. Do not add logging that could include headers or bodies.
 */
class RingClient(
    httpClient: OkHttpClient = OkHttpClient(),
    private val endpoints: RingEndpoints = RingEndpoints(),
    /** Name shown for this client in Ring's "Authorized Client Devices" list, if a session is created. */
    private val deviceModel: String = DEFAULT_DEVICE_MODEL,
    /** Called when Ring required a session (see [createSession]). For diagnostics only. */
    private val onSessionCreated: () -> Unit = {},
    /** Called after every HTTP exchange. For diagnostics only; carries no headers or bodies. */
    private val onExchange: (HttpExchange) -> Unit = {},
) {
    private val http: OkHttpClient = httpClient.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        // OkHttp may silently resend a POST after a connection failure. For a refresh that would
        // use the same refresh token twice, which locks us out. Fail instead and let the caller decide.
        .retryOnConnectionFailure(false)
        .build()

    // ---------------------------------------------------------------------------------------------
    // OAuth
    // ---------------------------------------------------------------------------------------------

    /**
     * Password login. Without [twoFactorCode] Ring usually answers with [LoginResult.TwoFactorRequired]
     * and sends a code. Then call again with the same [hardwareId] and the code.
     *
     * @throws RingException.InvalidCredentials, RingException.InvalidTwoFactorCode,
     *   RingException.RateLimited, RingException.Network, RingException.Http, RingException.InvalidResponse
     */
    suspend fun login(
        email: String,
        password: String,
        hardwareId: String,
        twoFactorCode: String? = null,
    ): LoginResult {
        val result = postToken(
            grant = mapOf(
                "grant_type" to "password",
                "password" to password,
                "username" to email,
            ),
            hardwareId = hardwareId,
            twoFactorCode = twoFactorCode,
        )
        return when {
            result.isSuccessful -> LoginResult.Success(parseTokens(result.body))
            result.code == 412 -> {
                val body = result.jsonObjectOrNull()
                LoginResult.TwoFactorRequired(
                    method = TwoFactorMethod.fromRing(body?.string("tsv_state")),
                    maskedPhone = body?.string("phone"),
                )
            }
            else -> throw oauthError(result, isRefresh = false)
        }
    }

    /**
     * Exchanges [refreshToken] for new tokens. Ring invalidates [refreshToken] as soon as this
     * succeeds, so the caller must persist [RingTokens.refreshToken] before doing anything else.
     *
     * Never call this twice in parallel with the same refresh token.
     *
     * @throws RingException.InvalidRefreshToken (re-pairing needed), RingException.RateLimited,
     *   RingException.Network, RingException.Http, RingException.InvalidResponse
     */
    suspend fun refresh(refreshToken: String, hardwareId: String): RingTokens {
        val result = postToken(
            grant = mapOf(
                "grant_type" to "refresh_token",
                "refresh_token" to refreshToken,
            ),
            hardwareId = hardwareId,
            twoFactorCode = null,
        )
        if (!result.isSuccessful) throw oauthError(result, isRefresh = true)
        return parseTokens(result.body)
    }

    private suspend fun postToken(
        grant: Map<String, String>,
        hardwareId: String,
        twoFactorCode: String?,
    ): HttpResult {
        // Same body and headers as ring-client-api: JSON body, 2fa headers always present.
        val body = buildJsonObject {
            put("client_id", CLIENT_ID)
            put("scope", SCOPE)
            grant.forEach { (key, value) -> put(key, value) }
        }
        val request = Request.Builder()
            .url(endpoints.oauthTokenUrl)
            .header("2fa-support", "true")
            .header("2fa-code", twoFactorCode.orEmpty())
            .header("hardware_id", hardwareId)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return execute(request)
    }

    private fun parseTokens(body: String): RingTokens {
        val json = parseJson(body) as? JsonObject
            ?: throw RingException.InvalidResponse("token response is not a JSON object")
        val accessToken = json.string("access_token")
        val refreshToken = json.string("refresh_token")
        val expiresIn = (json["expires_in"] as? JsonPrimitive)?.longOrNull
        // Never hand out a response without a refresh token: storing it would lose the working one.
        if (accessToken.isNullOrEmpty()) throw RingException.InvalidResponse("access_token missing")
        if (refreshToken.isNullOrEmpty()) throw RingException.InvalidResponse("refresh_token missing")
        if (expiresIn == null || expiresIn <= 0) throw RingException.InvalidResponse("expires_in missing")
        return RingTokens(accessToken, refreshToken, expiresIn)
    }

    private fun oauthError(result: HttpResult, isRefresh: Boolean): RingException {
        val body = result.jsonObjectOrNull()
        val error = body?.string("error").orEmpty()
        val description = body?.string("error_description").orEmpty()
        return when {
            result.code == 429 || description == "too many requests from dependency service" ->
                RingException.RateLimited(result.retryAfterSeconds())
            isRefresh && (result.code == 400 || result.code == 401) ->
                RingException.InvalidRefreshToken(result.code)
            result.code == 400 && error.startsWith("Verification Code") ->
                RingException.InvalidTwoFactorCode()
            result.code == 400 || result.code == 401 ->
                RingException.InvalidCredentials(result.code)
            else -> RingException.Http(result.code)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // API
    // ---------------------------------------------------------------------------------------------

    /**
     * Lists the account's intercoms (`other` array of `ring_devices`, kind `intercom_handset_*`).
     *
     * @throws RingException.Unauthorized, RingException.RateLimited, RingException.Network,
     *   RingException.Http, RingException.InvalidResponse
     */
    suspend fun listIntercoms(accessToken: String, hardwareId: String): List<RingIntercom> {
        val result = apiRequest(
            Request.Builder().url(apiUrl("clients_api/ring_devices")).get(),
            accessToken,
            hardwareId,
        )
        val json = parseJson(result.body) as? JsonObject
            ?: throw RingException.InvalidResponse("device list is not a JSON object")
        val others = json["other"] as? JsonArray ?: return emptyList()
        return others.mapNotNull { element ->
            val device = element as? JsonObject ?: return@mapNotNull null
            val kind = device.string("kind") ?: return@mapNotNull null
            if (!kind.startsWith(INTERCOM_KIND_PREFIX)) return@mapNotNull null
            val id = (device["id"] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null
            RingIntercom(id = id, name = device.string("description") ?: "Intercom $id", kind = kind)
        }
    }

    /**
     * Opens the door. Only works if the intercom is set to "Direct Unlock" in the Ring app.
     *
     * @return the `result.code` Ring sent back (0 = success), or null if the response had none
     * @throws RingException.Unauthorized (refresh once, then retry), RingException.UnlockRejected,
     *   RingException.RateLimited, RingException.Network, RingException.Http
     */
    suspend fun unlock(accessToken: String, hardwareId: String, deviceId: Long): Int? {
        // ring-client-api sends user_id 0 and no request id; python-ring-doorbell sends a random
        // request id and user_id -1 by default. Both are known to work; we use 0 plus an id.
        val body = buildJsonObject {
            put("command_name", "device_rpc")
            putJsonObject("request") {
                put("id", UUID.randomUUID().toString())
                put("jsonrpc", "2.0")
                put("method", "unlock_door")
                putJsonObject("params") {
                    put("door_id", 0)
                    put("user_id", 0)
                }
            }
        }
        val result = apiRequest(
            Request.Builder()
                .url(apiUrl("commands/v1/devices/$deviceId/device_rpc"))
                .put(body.toString().toRequestBody(JSON_MEDIA_TYPE)),
            accessToken,
            hardwareId,
            timeoutSeconds = UNLOCK_TIMEOUT_SECONDS,
        )
        // python-ring-doorbell treats result.code == 0 as success. ring-client-api ignores the body.
        // We accept any 2xx unless Ring explicitly reports a non-zero code.
        val resultCode = ((parseJson(result.body) as? JsonObject)?.get("result") as? JsonObject)
            ?.let { (it["code"] as? JsonPrimitive)?.intOrNull }
        if (resultCode != null && resultCode != 0) throw RingException.UnlockRejected(resultCode)
        return resultCode
    }

    /**
     * Registers [hardwareId] as a client session. ring-client-api only does this when an API call
     * returns 404 mentioning the hardware ID, and so do we (automatically, in [apiRequest]).
     */
    suspend fun createSession(accessToken: String, hardwareId: String) {
        val body = buildJsonObject {
            putJsonObject("device") {
                put("hardware_id", hardwareId)
                putJsonObject("metadata") {
                    put("api_version", API_VERSION)
                    put("device_model", deviceModel)
                }
                put("os", "android")
            }
        }
        val result = execute(
            authorized(
                Request.Builder()
                    .url(apiUrl("clients_api/session"))
                    .post(body.toString().toRequestBody(JSON_MEDIA_TYPE)),
                accessToken,
                hardwareId,
            ),
        )
        throwIfApiError(result)
    }

    private suspend fun apiRequest(
        builder: Request.Builder,
        accessToken: String,
        hardwareId: String,
        timeoutSeconds: Long? = null,
    ): HttpResult {
        val request = authorized(builder, accessToken, hardwareId)
        var result = execute(request, timeoutSeconds)
        if (result.code == 404 && result.body.contains(hardwareId)) {
            // "Session hardware_id not found": create a session once and retry.
            createSession(accessToken, hardwareId)
            onSessionCreated()
            result = execute(request, timeoutSeconds)
        }
        throwIfApiError(result)
        return result
    }

    private fun authorized(builder: Request.Builder, accessToken: String, hardwareId: String): Request =
        builder
            .header("Authorization", "Bearer $accessToken")
            .header("hardware_id", hardwareId)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .build()

    private fun throwIfApiError(result: HttpResult) {
        when {
            result.isSuccessful -> Unit
            result.code == 401 -> throw RingException.Unauthorized()
            result.code == 429 -> throw RingException.RateLimited(result.retryAfterSeconds())
            else -> throw RingException.Http(result.code)
        }
    }

    private fun apiUrl(path: String): HttpUrl = endpoints.apiBaseUrl.resolve(path)
        ?: error("Invalid API path")

    // ---------------------------------------------------------------------------------------------
    // HTTP plumbing
    // ---------------------------------------------------------------------------------------------

    private class HttpResult(val code: Int, val body: String, val headers: Headers) {
        val isSuccessful get() = code in 200..299

        fun jsonObjectOrNull(): JsonObject? = parseJson(body) as? JsonObject

        fun retryAfterSeconds(): Long? = headers["Retry-After"]?.trim()?.toLongOrNull()
    }

    private suspend fun execute(request: Request, timeoutSeconds: Long? = null): HttpResult {
        val call = http.newCall(request)
        if (timeoutSeconds != null) call.timeout().timeout(timeoutSeconds, TimeUnit.SECONDS)
        val startedAt = System.nanoTime()
        fun elapsedMs() = (System.nanoTime() - startedAt) / 1_000_000
        val result = try {
            call.await().use { response ->
                HttpResult(response.code, response.body.string(), response.headers)
            }
        } catch (e: IOException) {
            onExchange(HttpExchange(request.method, request.url.encodedPath, null, elapsedMs(), e.javaClass.simpleName, null))
            throw RingException.Network(e)
        }
        val ringError = if (result.isSuccessful) {
            null
        } else {
            result.jsonObjectOrNull()?.let { body ->
                listOfNotNull(body.string("error"), body.string("error_description"))
                    .joinToString(" / ")
                    .take(MAX_DIAGNOSTIC_ERROR_LENGTH)
                    .ifEmpty { null }
            }
        }
        onExchange(HttpExchange(request.method, request.url.encodedPath, result.code, elapsedMs(), null, ringError))
        return result
    }

    private suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) {
                continuation.resume(response) { _, value, _ -> value.close() }
            }

            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWithException(e)
            }
        })
    }

    companion object {
        const val CLIENT_ID = "ring_official_android"
        const val SCOPE = "client"
        const val USER_AGENT = "android:com.ringapp"
        const val API_VERSION = 11
        const val UNLOCK_TIMEOUT_SECONDS = 10L
        const val INTERCOM_KIND_PREFIX = "intercom_handset"
        const val DEFAULT_DEVICE_MODEL = "Intercom Unlock"
        private const val MAX_DIAGNOSTIC_ERROR_LENGTH = 120

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val json = Json { ignoreUnknownKeys = true }

        /** A fresh random hardware ID for one installation (the watch). */
        fun newHardwareId(): String = UUID.randomUUID().toString()

        private fun parseJson(body: String): JsonElement? =
            if (body.isBlank()) null else runCatching { json.parseToJsonElement(body) }.getOrNull()

        private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.contentOrNull
    }
}
