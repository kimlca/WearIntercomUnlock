package io.github.kimlca.intercomunlock.update

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** One APK of a GitHub release, e.g. `phone-0.2.3.apk` of `v0.2.3`. */
data class ReleaseAsset(
    val tag: String,
    val name: String,
    val downloadUrl: String,
    val size: Long?,
    val prerelease: Boolean,
)

/** Progress of a download. [totalBytes] is null if the server sent no length. */
data class DownloadProgress(val bytes: Long, val totalBytes: Long?) {
    /** 0–100, or null while the total size is unknown. 100 only once the last byte arrived. */
    val percent: Int?
        get() = totalBytes?.takeIf { it > 0 }?.let { total -> ((bytes.coerceIn(0, total) * 100) / total).toInt() }
}

class UpdateException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Finds and downloads release APKs of the public GitHub repository, for the in-app updaters of
 * phone and watch. Pre-releases count as well: test builds are published as pre-releases.
 * Logic follows GalaxyTimerSync's ReleaseUpdater; Android installation is done by the apps.
 */
class ReleaseCatalog(
    httpClient: OkHttpClient = OkHttpClient(),
    private val releasesUrl: HttpUrl = RELEASES_URL.toHttpUrl(),
) {
    private val http = httpClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    /**
     * The newest non-draft release with an asset `<assetPrefix>-*.apk`, or null if there is none.
     * GitHub lists the newest release first.
     */
    suspend fun newestAsset(assetPrefix: String): ReleaseAsset? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(releasesUrl)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", USER_AGENT)
            .build()
        val body = http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw UpdateException("GitHub answered with HTTP ${response.code}")
            response.body.string()
        }
        val releases = runCatching { json.parseToJsonElement(body) as? JsonArray }.getOrNull()
            ?: throw UpdateException("Unexpected answer from GitHub")
        for (element in releases) {
            val release = element as? JsonObject ?: continue
            if (release.bool("draft") == true) continue
            val assets = release["assets"] as? JsonArray ?: continue
            for (assetElement in assets) {
                val asset = assetElement as? JsonObject ?: continue
                val name = asset.string("name") ?: continue
                if (name.startsWith("$assetPrefix-") && name.endsWith(".apk")) {
                    return@withContext ReleaseAsset(
                        tag = release.string("tag_name").orEmpty(),
                        name = name,
                        downloadUrl = asset.string("browser_download_url") ?: continue,
                        size = (asset["size"] as? JsonPrimitive)?.longOrNull,
                        prerelease = release.bool("prerelease") == true,
                    )
                }
            }
        }
        null
    }

    /** Downloads [asset] to [target]. Fails if the download is shorter than announced. */
    suspend fun download(asset: ReleaseAsset, target: File, onProgress: (DownloadProgress) -> Unit) =
        withContext(Dispatchers.IO) {
            val request = Request.Builder().url(asset.downloadUrl).header("User-Agent", USER_AGENT).build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw UpdateException("Download failed (HTTP ${response.code})")
                val total = response.body.contentLength().takeIf { it > 0 } ?: asset.size
                var received = 0L
                onProgress(DownloadProgress(0, total))
                response.body.byteStream().use { input ->
                    target.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            received += read
                            onProgress(DownloadProgress(received, total))
                        }
                    }
                }
                if (total != null && received != total) {
                    target.delete()
                    throw UpdateException("Download incomplete ($received of $total bytes)")
                }
            }
        }

    companion object {
        const val RELEASES_URL = "https://api.github.com/repos/kimlca/WearIntercomUnlock/releases?per_page=30"
        private const val USER_AGENT = "IntercomUnlock-Updater"
        private val json = Json { ignoreUnknownKeys = true }

        private fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        private fun JsonObject.bool(key: String) = (this[key] as? JsonPrimitive)?.booleanOrNull
    }
}
