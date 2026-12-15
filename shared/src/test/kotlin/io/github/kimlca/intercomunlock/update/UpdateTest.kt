package io.github.kimlca.intercomunlock.update

import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UpdateTest {
    // --- AppVersion (tests from GalaxyTimerSync) --------------------------------------------------

    @Test
    fun `parses tags and version names`() {
        assertEquals(listOf(0, 1, 10), AppVersion.parse("v0.1.10"))
        assertEquals(listOf(1, 2), AppVersion.parse("1.2-beta.1"))
        assertNull(AppVersion.parse(""))
        assertNull(AppVersion.parse("latest"))
        assertNull(AppVersion.parse("1..2"))
    }

    @Test
    fun `compares numerically not lexically`() {
        assertEquals(true, AppVersion.isNewer("v0.2.10", "0.2.9"))
        assertEquals(false, AppVersion.isNewer("v0.2.9", "0.2.10"))
        assertEquals(false, AppVersion.isNewer("v0.2.2", "0.2.2"))
        assertEquals(0, AppVersion.compare("1.0", "1.0.0"))
        assertNull(AppVersion.isNewer("nightly", "0.2.2"))
    }

    // --- DownloadProgress -------------------------------------------------------------------------

    @Test
    fun `download percent`() {
        assertEquals(45, DownloadProgress(45, 100).percent)
        assertEquals(99, DownloadProgress(999, 1000).percent)
        assertEquals(100, DownloadProgress(5000, 4000).percent)
        assertNull(DownloadProgress(10, null).percent)
        assertNull(DownloadProgress(10, 0).percent)
    }

    // --- ReleaseCatalog ---------------------------------------------------------------------------

    private val server = MockWebServer()
    private lateinit var catalog: ReleaseCatalog

    @BeforeTest
    fun setUp() {
        server.start()
        catalog = ReleaseCatalog(releasesUrl = server.url("/releases"))
    }

    @AfterTest
    fun tearDown() = server.close()

    private fun respond(code: Int, body: String) =
        server.enqueue(MockResponse.Builder().code(code).body(body).build())

    private val releases = """
        [
          {"tag_name": "v0.2.4", "draft": true, "prerelease": true,
           "assets": [{"name": "phone-0.2.4.apk", "browser_download_url": "http://x/phone-0.2.4.apk", "size": 1}]},
          {"tag_name": "v0.2.3", "draft": false, "prerelease": true,
           "assets": [{"name": "watch-0.2.3.apk", "browser_download_url": "http://x/watch-0.2.3.apk", "size": 5},
                      {"name": "phone-0.2.3.apk", "browser_download_url": "http://x/phone-0.2.3.apk", "size": 10}]},
          {"tag_name": "v0.2.2", "draft": false, "prerelease": false,
           "assets": [{"name": "phone-0.2.2.apk", "browser_download_url": "http://x/phone-0.2.2.apk"}]}
        ]
    """.trimIndent()

    @Test
    fun `newest asset skips drafts and includes pre-releases`() = runBlocking {
        respond(200, releases)

        val asset = catalog.newestAsset("phone")!!

        assertEquals("v0.2.3", asset.tag)
        assertEquals("phone-0.2.3.apk", asset.name)
        assertEquals(10L, asset.size)
        assertTrue(asset.prerelease)
        val request = server.takeRequest()
        assertEquals("application/vnd.github+json", request.headers["Accept"])
    }

    @Test
    fun `newest asset by prefix`() = runBlocking {
        respond(200, releases)
        assertEquals("watch-0.2.3.apk", catalog.newestAsset("watch")!!.name)
    }

    @Test
    fun `no matching asset`() = runBlocking {
        respond(200, """[{"tag_name":"v1","assets":[{"name":"notes.txt"}]}]""")
        assertNull(catalog.newestAsset("phone"))
    }

    @Test
    fun `github error`() {
        respond(403, """{"message":"rate limit"}""")
        assertFailsWith<UpdateException> { runBlocking { catalog.newestAsset("phone") } }
    }

    @Test
    fun `download writes file and reports progress`() = runBlocking {
        val content = ByteArray(200_000) { it.toByte() }
        server.enqueue(MockResponse.Builder().code(200).body(okio.Buffer().write(content)).build())
        val target = File.createTempFile("apk", ".apk").apply { deleteOnExit() }
        val progress = mutableListOf<DownloadProgress>()

        catalog.download(ReleaseAsset("v1", "phone-1.apk", server.url("/phone-1.apk").toString(), null, false), target) {
            progress += it
        }

        assertTrue(content.contentEquals(target.readBytes()))
        assertEquals(0, progress.first().percent)
        assertEquals(100, progress.last().percent)
    }

    @Test
    fun `download shorter than the release size fails and deletes the file`() {
        // Chunked: no Content-Length, so the size from the release listing is the reference.
        server.enqueue(MockResponse.Builder().code(200).chunkedBody("short", 2).build())
        val target = File.createTempFile("apk", ".apk").apply { deleteOnExit() }

        assertFailsWith<UpdateException> {
            runBlocking {
                catalog.download(ReleaseAsset("v1", "phone-1.apk", server.url("/x").toString(), 999, false), target) {}
            }
        }
        assertFalse(target.exists())
    }
}
