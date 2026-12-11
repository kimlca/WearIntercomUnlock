package io.github.kimlca.intercomunlock.ring

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RingClientTest {
    private val server = MockWebServer()
    private lateinit var client: RingClient
    private var sessionsCreated = 0

    private val hardwareId = "11111111-2222-3333-4444-555555555555"

    @BeforeTest
    fun setUp() {
        server.start()
        client = RingClient(
            endpoints = RingEndpoints(
                oauthTokenUrl = server.url("/oauth/token"),
                apiBaseUrl = server.url("/"),
            ),
            onSessionCreated = { sessionsCreated++ },
        )
    }

    @AfterTest
    fun tearDown() {
        server.close()
    }

    private fun respond(code: Int, body: String = "", headers: Map<String, String> = emptyMap()) {
        val builder = MockResponse.Builder().code(code).body(body)
        headers.forEach { (name, value) -> builder.addHeader(name, value) }
        server.enqueue(builder.build())
    }

    private fun RecordedRequest.json(): JsonObject = Json.parseToJsonElement(body!!.utf8()).jsonObject

    private fun JsonObject.str(key: String) = this[key]!!.jsonPrimitive.content

    private val tokenBody = """{"access_token":"AT1","refresh_token":"RT2","expires_in":14400,"scope":"client","token_type":"Bearer"}"""

    // --- login -----------------------------------------------------------------------------------

    @Test
    fun `login sends ring-client-api compatible request and returns tokens`() = runBlocking {
        respond(200, tokenBody)

        val result = client.login("me@example.com", "secret", hardwareId)

        val tokens = assertIs<LoginResult.Success>(result).tokens
        assertEquals("AT1", tokens.accessToken)
        assertEquals("RT2", tokens.refreshToken)
        assertEquals(14400, tokens.expiresInSeconds)

        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/oauth/token", request.url.encodedPath)
        assertEquals("true", request.headers["2fa-support"])
        assertEquals("", request.headers["2fa-code"])
        assertEquals(hardwareId, request.headers["hardware_id"])
        assertEquals("android:com.ringapp", request.headers["User-Agent"])
        assertTrue(request.headers["Content-Type"]!!.startsWith("application/json"))
        val body = request.json()
        assertEquals("ring_official_android", body.str("client_id"))
        assertEquals("client", body.str("scope"))
        assertEquals("password", body.str("grant_type"))
        assertEquals("me@example.com", body.str("username"))
        assertEquals("secret", body.str("password"))
    }

    @Test
    fun `login with 412 asks for 2FA`() = runBlocking {
        respond(412, """{"next_time_in_secs":60,"phone":"+49******12","tsv_state":"sms"}""")

        val result = client.login("me@example.com", "secret", hardwareId)

        assertEquals(LoginResult.TwoFactorRequired(TwoFactorMethod.SMS, "+49******12"), result)
    }

    @Test
    fun `login with 412 without details still asks for 2FA`() = runBlocking {
        respond(412)
        assertEquals(LoginResult.TwoFactorRequired(null, null), client.login("a", "b", hardwareId))
    }

    @Test
    fun `login sends 2FA code header`() = runBlocking {
        respond(200, tokenBody)

        client.login("me@example.com", "secret", hardwareId, twoFactorCode = "123456")

        assertEquals("123456", server.takeRequest().headers["2fa-code"])
    }

    @Test
    fun `wrong 2FA code`() {
        respond(400, """{"error":"Verification Code is invalid or expired"}""")
        assertFailsWith<RingException.InvalidTwoFactorCode> {
            runBlocking { client.login("a", "b", hardwareId, "000000") }
        }
    }

    @Test
    fun `wrong password`() {
        respond(401, """{"error":"access_denied","error_description":"invalid user credentials"}""")
        val e = assertFailsWith<RingException.InvalidCredentials> {
            runBlocking { client.login("a", "wrong", hardwareId) }
        }
        assertEquals(401, e.httpStatus)
    }

    @Test
    fun `429 is rate limited with retry-after`() {
        respond(429, headers = mapOf("Retry-After" to "120"))
        val e = assertFailsWith<RingException.RateLimited> {
            runBlocking { client.login("a", "b", hardwareId) }
        }
        assertEquals(120, e.retryAfterSeconds)
    }

    @Test
    fun `too many 2FA codes is rate limited`() {
        respond(400, """{"error":"invalid_request","error_description":"too many requests from dependency service"}""")
        assertFailsWith<RingException.RateLimited> {
            runBlocking { client.login("a", "b", hardwareId) }
        }
    }

    // --- refresh ---------------------------------------------------------------------------------

    @Test
    fun `refresh sends refresh grant and returns rotated tokens`() = runBlocking {
        respond(200, tokenBody)

        val tokens = client.refresh("RT1", hardwareId)

        assertEquals("RT2", tokens.refreshToken)
        val request = server.takeRequest()
        assertEquals(hardwareId, request.headers["hardware_id"])
        val body = request.json()
        assertEquals("refresh_token", body.str("grant_type"))
        assertEquals("RT1", body.str("refresh_token"))
        assertEquals("ring_official_android", body.str("client_id"))
        assertFalse(body.containsKey("password"))
    }

    @Test
    fun `refresh with invalid grant needs re-pairing`() {
        for (status in listOf(400, 401)) {
            respond(status, """{"error":"invalid_grant"}""")
            val e = assertFailsWith<RingException.InvalidRefreshToken> {
                runBlocking { client.refresh("RT1", hardwareId) }
            }
            assertEquals(status, e.httpStatus)
        }
    }

    @Test
    fun `refresh response without refresh token is rejected`() {
        respond(200, """{"access_token":"AT1","expires_in":14400}""")
        assertFailsWith<RingException.InvalidResponse> {
            runBlocking { client.refresh("RT1", hardwareId) }
        }
    }

    @Test
    fun `refresh response without expires_in is rejected`() {
        respond(200, """{"access_token":"AT1","refresh_token":"RT2"}""")
        assertFailsWith<RingException.InvalidResponse> {
            runBlocking { client.refresh("RT1", hardwareId) }
        }
    }

    @Test
    fun `server error on refresh is not treated as invalid token`() {
        respond(503)
        val e = assertFailsWith<RingException.Http> {
            runBlocking { client.refresh("RT1", hardwareId) }
        }
        assertEquals(503, e.httpStatus)
    }

    // --- devices ---------------------------------------------------------------------------------

    @Test
    fun `listIntercoms returns only intercoms from other`() = runBlocking {
        respond(
            200,
            """
            {
              "doorbots": [{"id": 1, "description": "Klingel", "kind": "doorbell_v4"}],
              "other": [
                {"id": 12345, "description": "Haustür", "kind": "intercom_handset_audio", "extra": {"a": 1}},
                {"id": 67890, "description": "Hof", "kind": "intercom_handset_video"},
                {"id": 2, "description": "Bridge", "kind": "base_station_v1"},
                {"id": "broken", "kind": "intercom_handset_audio"}
              ]
            }
            """.trimIndent(),
        )

        val intercoms = client.listIntercoms("AT1", hardwareId)

        assertEquals(
            listOf(
                RingIntercom(12345, "Haustür", "intercom_handset_audio"),
                RingIntercom(67890, "Hof", "intercom_handset_video"),
            ),
            intercoms,
        )
        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/clients_api/ring_devices", request.url.encodedPath)
        assertEquals("Bearer AT1", request.headers["Authorization"])
        assertEquals(hardwareId, request.headers["hardware_id"])
        assertEquals("android:com.ringapp", request.headers["User-Agent"])
    }

    @Test
    fun `listIntercoms without other array is empty`() = runBlocking {
        respond(200, """{"doorbots":[]}""")
        assertTrue(client.listIntercoms("AT1", hardwareId).isEmpty())
    }

    @Test
    fun `404 for unknown hardware id creates a session and retries`() = runBlocking {
        respond(404, """{"error":"Session hardware_id $hardwareId not found"}""")
        respond(201, """{"profile":{}}""")
        respond(200, """{"other":[{"id":1,"description":"Tür","kind":"intercom_handset_audio"}]}""")

        val intercoms = client.listIntercoms("AT1", hardwareId)

        assertEquals(1, intercoms.size)
        assertEquals(1, sessionsCreated)
        server.takeRequest()
        val session = server.takeRequest()
        assertEquals("POST", session.method)
        assertEquals("/clients_api/session", session.url.encodedPath)
        assertEquals("Bearer AT1", session.headers["Authorization"])
        val device = session.json()["device"]!!.jsonObject
        assertEquals(hardwareId, device.str("hardware_id"))
        assertEquals("android", device.str("os"))
        assertEquals(11, device["metadata"]!!.jsonObject["api_version"]!!.jsonPrimitive.int)
        assertEquals("/clients_api/ring_devices", server.takeRequest().url.encodedPath)
    }

    @Test
    fun `other 404 is a plain http error`() {
        respond(404, """{"error":"not found"}""")
        assertFailsWith<RingException.Http> {
            runBlocking { client.listIntercoms("AT1", hardwareId) }
        }
        assertEquals(0, sessionsCreated)
    }

    // --- unlock ----------------------------------------------------------------------------------

    @Test
    fun `unlock sends device_rpc`() = runBlocking {
        respond(200, """{"result":{"code":0}}""")

        assertEquals(0, client.unlock("AT1", hardwareId, 12345))

        val request = server.takeRequest()
        assertEquals("PUT", request.method)
        assertEquals("/commands/v1/devices/12345/device_rpc", request.url.encodedPath)
        assertEquals("Bearer AT1", request.headers["Authorization"])
        val body = request.json()
        assertEquals("device_rpc", body.str("command_name"))
        val rpc = body["request"]!!.jsonObject
        assertEquals("2.0", rpc.str("jsonrpc"))
        assertEquals("unlock_door", rpc.str("method"))
        assertTrue(rpc.str("id").isNotBlank())
        val params = rpc["params"]!!.jsonObject
        assertEquals(0, params["door_id"]!!.jsonPrimitive.int)
        assertEquals(0, params["user_id"]!!.jsonPrimitive.int)
    }

    @Test
    fun `unlock accepts 2xx without result`() = runBlocking {
        respond(204)
        assertNull(client.unlock("AT1", hardwareId, 1))
    }

    @Test
    fun `unlock with non-zero result code is rejected`() {
        respond(200, """{"result":{"code":3}}""")
        val e = assertFailsWith<RingException.UnlockRejected> {
            runBlocking { client.unlock("AT1", hardwareId, 1) }
        }
        assertEquals(3, e.resultCode)
    }

    @Test
    fun `unlock with expired access token is unauthorized`() {
        respond(401)
        assertFailsWith<RingException.Unauthorized> {
            runBlocking { client.unlock("AT1", hardwareId, 1) }
        }
    }

    @Test
    fun `network failure`() {
        server.close()
        assertFailsWith<RingException.Network> {
            runBlocking { client.unlock("AT1", hardwareId, 1) }
        }
    }

    // --- no secrets in strings -------------------------------------------------------------------

    @Test
    fun `tokens are redacted in toString`() {
        val tokens = RingTokens("ACCESS-SECRET", "REFRESH-SECRET", 100)
        for (text in listOf(tokens.toString(), LoginResult.Success(tokens).toString())) {
            assertFalse("SECRET" in text, text)
        }
    }

    @Test
    fun `error messages contain no response bodies`() {
        respond(401, """{"error":"access_denied","error_description":"SECRET-ECHO"}""")
        val e = assertFailsWith<RingException> { runBlocking { client.login("a", "SECRET-PW", hardwareId) } }
        assertFalse("SECRET" in e.message.orEmpty())
    }
}
