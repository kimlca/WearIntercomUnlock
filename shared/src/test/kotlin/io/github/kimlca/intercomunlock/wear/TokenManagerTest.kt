package io.github.kimlca.intercomunlock.wear

import io.github.kimlca.intercomunlock.ring.RingClient
import io.github.kimlca.intercomunlock.ring.RingEndpoints
import io.github.kimlca.intercomunlock.ring.RingException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TokenManagerTest {

    /** In-memory store that records the order of saves relative to HTTP requests. */
    private inner class FakeStore(var credentials: WatchCredentials?) : CredentialStore {
        override suspend fun load() = credentials
        override suspend fun save(credentials: WatchCredentials) {
            this.credentials = credentials
            timeline += "save rt=${credentials.refreshToken} repair=${credentials.needsRepairing}"
        }
        override suspend fun clear() {
            credentials = null
        }
    }

    private val server = MockWebServer()
    private val timeline = mutableListOf<String>()
    private var now = 1_000_000_000L
    private val refreshCount = AtomicInteger()

    /** Responses for unlock calls, consumed in order; refreshes are answered by [refreshResponse]. */
    private val unlockResponses = ArrayDeque<MockResponse>()
    private var refreshResponse: () -> MockResponse = {
        val n = refreshCount.get()
        json(200, """{"access_token":"AT$n","refresh_token":"RT$n","expires_in":14400}""")
    }

    private lateinit var store: FakeStore
    private lateinit var manager: TokenManager

    private fun json(code: Int, body: String = "") = MockResponse.Builder().code(code).body(body).build()

    private fun credentials(
        accessToken: String = "AT0",
        refreshToken: String = "RT0",
        expiresInMs: Long = 4 * 3600_000L,
    ) = WatchCredentials(
        refreshToken = refreshToken,
        accessToken = accessToken,
        accessTokenExpiresAt = now + expiresInMs,
        hardwareId = "hw",
        deviceId = 42,
        deviceName = "Eingang",
        refreshTokenRenewedAt = now,
    )

    @BeforeTest
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (request.url.encodedPath == "/oauth/token") {
                    val body = Json.parseToJsonElement(request.body!!.utf8()).jsonObject
                    val rt = body["refresh_token"]!!.jsonPrimitive.content
                    val n = refreshCount.incrementAndGet()
                    synchronized(timeline) { timeline += "refresh#$n with $rt" }
                    Thread.sleep(50) // widen the race window for the concurrency test
                    refreshResponse()
                } else {
                    val auth = request.headers["Authorization"]
                    synchronized(timeline) { timeline += "unlock with $auth" }
                    synchronized(unlockResponses) { unlockResponses.removeFirstOrNull() } ?: json(200, """{"result":{"code":0}}""")
                }
            }
        }
        server.start()
        val client = RingClient(
            endpoints = RingEndpoints(oauthTokenUrl = server.url("/oauth/token"), apiBaseUrl = server.url("/")),
        )
        store = FakeStore(credentials())
        manager = TokenManager(store, client, clock = { now })
    }

    @AfterTest
    fun tearDown() = server.close()

    @Test
    fun `valid token unlocks without refresh`() = runBlocking {
        assertEquals(UnlockResult.Success(0), manager.unlock())
        assertEquals(listOf("unlock with Bearer AT0"), timeline)
    }

    @Test
    fun `token expiring within 5 minutes is refreshed and persisted before use`() = runBlocking {
        store.credentials = credentials(expiresInMs = 4 * 60_000L)

        assertEquals(UnlockResult.Success(0), manager.unlock())

        assertEquals(
            listOf("refresh#1 with RT0", "save rt=RT1 repair=false", "unlock with Bearer AT1"),
            timeline,
        )
        assertEquals(now + 14400_000L, store.credentials!!.accessTokenExpiresAt)
    }

    @Test
    fun `parallel callers share one refresh`() = runBlocking {
        store.credentials = credentials(expiresInMs = 0)

        val results = (1..5).map { async { manager.unlock() } }.awaitAll()

        assertTrue(results.all { it == UnlockResult.Success(0) })
        assertEquals(1, refreshCount.get(), timeline.toString())
        assertEquals("RT1", store.credentials!!.refreshToken)
    }

    @Test
    fun `401 refreshes once and retries`() = runBlocking {
        unlockResponses += json(401)

        assertEquals(UnlockResult.Success(0), manager.unlock())

        assertEquals(
            listOf("unlock with Bearer AT0", "refresh#1 with RT0", "save rt=RT1 repair=false", "unlock with Bearer AT1"),
            timeline,
        )
    }

    @Test
    fun `second 401 needs repairing`() = runBlocking {
        unlockResponses += json(401)
        unlockResponses += json(401)

        assertEquals(UnlockResult.NeedsRepairing, manager.unlock())
        assertTrue(store.credentials!!.needsRepairing)
        // Stays in that state without touching the network.
        timeline.clear()
        assertEquals(UnlockResult.NeedsRepairing, manager.unlock())
        assertTrue(timeline.isEmpty())
    }

    @Test
    fun `rejected refresh token needs repairing and keeps old token`() = runBlocking {
        store.credentials = credentials(expiresInMs = 0)
        refreshResponse = { json(400, """{"error":"invalid_grant"}""") }

        assertEquals(UnlockResult.NeedsRepairing, manager.unlock())

        assertTrue(store.credentials!!.needsRepairing)
        assertEquals("RT0", store.credentials!!.refreshToken)
    }

    @Test
    fun `server error during refresh keeps old token and does not need repairing`() = runBlocking {
        store.credentials = credentials(expiresInMs = 0)
        refreshResponse = { json(503) }

        val result = manager.unlock()

        assertIs<UnlockResult.Failed>(result)
        assertIs<RingException.Http>(result.error)
        assertFalse(store.credentials!!.needsRepairing)
        assertEquals("RT0", store.credentials!!.refreshToken)
    }

    @Test
    fun `unlock rejected by intercom is a failure, not a token problem`() = runBlocking {
        unlockResponses += json(200, """{"result":{"code":3}}""")

        val result = manager.unlock()

        assertIs<UnlockResult.Failed>(result)
        assertIs<RingException.UnlockRejected>(result.error)
        assertFalse(store.credentials!!.needsRepairing)
    }

    @Test
    fun `not paired`() = runBlocking {
        store.credentials = null
        assertEquals(UnlockResult.NotPaired, manager.unlock())
        assertEquals(RefreshResult.NotPaired, manager.refreshNow())
    }

    @Test
    fun `refreshNow always refreshes`() = runBlocking {
        val result = manager.refreshNow()

        assertEquals(RefreshResult.Success(now + 14400_000L), result)
        assertEquals(listOf("refresh#1 with RT0", "save rt=RT1 repair=false"), timeline)
    }

    @Test
    fun `periodic refresh skips a recently renewed token`() = runBlocking {
        val threeDays = 3 * 24 * 3600_000L
        store.credentials = credentials().copy(refreshTokenRenewedAt = now - threeDays + 1)

        assertEquals(RefreshResult.Skipped(now - threeDays + 1), manager.refreshIfOlderThan(threeDays))
        assertTrue(timeline.isEmpty())
    }

    @Test
    fun `periodic refresh renews an old token and persists it`() = runBlocking {
        val threeDays = 3 * 24 * 3600_000L
        store.credentials = credentials().copy(refreshTokenRenewedAt = now - threeDays)

        assertEquals(RefreshResult.Success(now + 14400_000L), manager.refreshIfOlderThan(threeDays))
        assertEquals(listOf("refresh#1 with RT0", "save rt=RT1 repair=false"), timeline)
        assertEquals(now, store.credentials!!.refreshTokenRenewedAt)
    }

    @Test
    fun `periodic refresh with rejected token needs repairing`() = runBlocking {
        store.credentials = credentials().copy(refreshTokenRenewedAt = 0)
        refreshResponse = { json(401, """{"error":"invalid_grant"}""") }

        assertEquals(RefreshResult.NeedsRepairing, manager.refreshIfOlderThan(1000))
        assertTrue(store.credentials!!.needsRepairing)
    }

    @Test
    fun `periodic refresh with network trouble fails and keeps the token`() = runBlocking {
        store.credentials = credentials().copy(refreshTokenRenewedAt = 0)
        refreshResponse = { json(503) }

        val result = manager.refreshIfOlderThan(1000)

        assertIs<RefreshResult.Failed>(result)
        assertEquals("RT0", store.credentials!!.refreshToken)
        assertFalse(store.credentials!!.needsRepairing)
    }

    @Test
    fun `pairing replaces credentials and clears needsRepairing`() = runBlocking {
        store.credentials = credentials().copy(needsRepairing = true)
        val payload = PairingPayload("p1", "RTnew", "ATnew", now + 1000_000, "hw2", 7, "Hof")

        manager.pair(WatchCredentials.fromPairing(payload, now))

        assertEquals(UnlockResult.Success(0), manager.unlock())
        assertEquals("unlock with Bearer ATnew", timeline.last())
    }

    @Test
    fun `secrets are not in toString`() {
        val text = credentials(accessToken = "SECRET-A", refreshToken = "SECRET-R").toString() +
            PairingPayload("p", "SECRET-R", "SECRET-A", 0, "hw", 1, "x").toString()
        assertFalse("SECRET" in text, text)
    }

    @Test
    fun `protocol round trip`() {
        val payload = PairingPayload("p", "r", "a", 5, "hw", 9, "Tür")
        assertEquals(payload, WearProtocol.decode(PairingPayload.serializer(), WearProtocol.encode(PairingPayload.serializer(), payload)))
        val status = WatchStatus(paired = true, deviceName = "Tür", needsRepairing = false, updatedAt = 3)
        assertEquals(status, WearProtocol.decode(WatchStatus.serializer(), WearProtocol.encode(WatchStatus.serializer(), status)))
    }
}
