package com.x8bit.bitwarden.data.platform.manager.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import com.bitwarden.core.data.manager.dispatcher.DispatcherManager
import com.bitwarden.network.service.DownloadService
import com.x8bit.bitwarden.BuildConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import timber.log.Timber
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Default implementation of [UpdateManager].
 *
 * All network work is wrapped in `try/catch`: a broken release endpoint or a dead mirror must
 * never affect the app's main flow. Only public release assets are downloaded, so no auth
 * headers (Token/Cookie) are ever attached to mirror requests.
 */
@Singleton
internal class UpdateManagerImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val downloadService: DownloadService,
    private val jsonParser: Json,
    private val dispatcherManager: DispatcherManager,
) : UpdateManager {

    /**
     * Dedicated client for metadata and route probing. Redirects are followed manually below so
     * that the final URL (and the 256 KB range) can be recorded, and so a single candidate cannot
     * hide a redirect chain longer than [MAX_REDIRECTS].
     */
    private val probeClient: OkHttpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .callTimeout(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()

    /** APK that was downloaded and verified, kept so install can be retried after permission grant. */
    @Volatile
    private var pendingApkFile: File? = null

    override suspend fun checkForUpdate(): AppUpdateInfo? = withContext(dispatcherManager.io) {
        try {
            val body = executeFollowingRedirects(
                client = probeClient,
                request = Request.Builder().url(VERSION_JSON_URL).build(),
            )?.use { response ->
                if (!response.isSuccessful) {
                    Timber.w("Update check: version.json HTTP ${response.code}")
                    return@withContext null
                }
                response.body?.string()
            }
            if (body.isNullOrBlank()) {
                Timber.w("Update check: empty version.json")
                return@withContext null
            }

            val version = jsonParser.decodeFromString<AndroidVersionJson>(body)
            val localBuildNumber = BuildConfig.WEBDAV_BUILD_NUMBER.toIntOrNull() ?: 0
            if (version.buildNumber <= localBuildNumber) {
                Timber.d(
                    "Update check: local build $localBuildNumber >= remote ${version.buildNumber}",
                )
                return@withContext null
            }

            val asset = version.assets.firstOrNull { it.name.endsWith(".apk", ignoreCase = true) }
            if (asset == null) {
                Timber.w("Update check: version.json has no APK asset")
                return@withContext null
            }

            AppUpdateInfo(
                buildNumber = version.buildNumber,
                versionName = version.versionName,
                notes = version.notes.orEmpty(),
                assetName = asset.name,
                sha256 = asset.sha256,
                size = asset.size,
            )
        } catch (e: Exception) {
            // Network / parse failure: silently skip the update check.
            Timber.w(e, "Update check failed")
            null
        }
    }

    override suspend fun downloadAndInstall(info: AppUpdateInfo): UpdateInstallResult =
        withContext(dispatcherManager.io) {
            try {
                val originalUrl = RELEASE_DOWNLOAD_BASE_URL + info.assetName
                // Probe all candidate routes concurrently, then try them in throughput order.
                val routes = probeRoutes(originalUrl).sortedByDescending { it.throughputBytesPerSec }
                val orderedPrefixes = routes.filter { it.ok }.map { it.prefix }
                // Keep unprobed (but configured) routes as a last resort.
                val allPrefixes = (orderedPrefixes + CANDIDATE_PREFIXES).distinct()
                if (allPrefixes.isEmpty()) {
                    return@withContext UpdateInstallResult.Failure("没有可用的下载线路")
                }

                val tempFile = File(context.cacheDir, DOWNLOAD_TEMP_FILE_NAME)
                var lastError: String? = null
                for (prefix in allPrefixes) {
                    val url = prefix + originalUrl
                    try {
                        if (tempFile.exists() && !tempFile.delete()) {
                            Timber.w("Update: failed to delete stale temp file")
                        }
                        val body = downloadService.getDataStream(url).getOrNull()
                        if (body == null) {
                            lastError = "下载失败：$url"
                            Timber.w(lastError)
                            continue
                        }
                        body.use { responseBody ->
                            FileOutputStream(tempFile).use { output ->
                                responseBody.byteStream().use { input ->
                                    input.copyTo(output, BUFFER_SIZE)
                                }
                            }
                        }

                        val actualSha256 = sha256(tempFile)
                        if (!actualSha256.equals(info.sha256, ignoreCase = true)) {
                            lastError = "SHA256 校验失败，已丢弃下载文件"
                            Timber.w("$lastError expected=${info.sha256} actual=$actualSha256")
                            tempFile.delete()
                            continue
                        }

                        pendingApkFile = tempFile
                        return@withContext startInstall(tempFile)
                    } catch (e: Exception) {
                        lastError = "下载失败：${e.message ?: "未知错误"}"
                        Timber.w(e, "Update download failed on route $prefix")
                        tempFile.delete()
                    }
                }
                UpdateInstallResult.Failure(lastError ?: "下载失败")
            } catch (e: Exception) {
                Timber.w(e, "Update download/install failed")
                UpdateInstallResult.Failure(e.message ?: "更新失败")
            }
        }

    override fun installPendingApk(): UpdateInstallResult {
        val file = pendingApkFile
        if (file == null || !file.exists()) {
            return UpdateInstallResult.Failure("安装包不存在，请重新下载")
        }
        return startInstall(file)
    }

    override fun canRequestPackageInstalls(): Boolean = try {
        context.packageManager.canRequestPackageInstalls()
    } catch (e: Exception) {
        Timber.w(e, "Failed to check install permission")
        false
    }

    /**
     * Starts the system package installer. The "install unknown apps" permission (Android 8+) is
     * checked first; the caller is expected to open ACTION_MANAGE_UNKNOWN_APP_SOURCES and then
     * retry via [installPendingApk].
     */
    private fun startInstall(file: File): UpdateInstallResult {
        if (!canRequestPackageInstalls()) {
            return UpdateInstallResult.NeedInstallPermission
        }
        return try {
            val uri: Uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file,
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, APK_MIME_TYPE)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            UpdateInstallResult.Success
        } catch (e: Exception) {
            Timber.w(e, "Failed to start APK install intent")
            UpdateInstallResult.Failure("无法打开安装器：${e.message ?: "未知错误"}")
        }
    }

    /**
     * Probes each configured prefix with a `Range: bytes=0-262143` GET, following redirects
     * manually (max [MAX_REDIRECTS]) and rejecting HTML/JSON error pages.
     */
    private suspend fun probeRoutes(originalUrl: String): List<RouteProbe> = coroutineScope {
        CANDIDATE_PREFIXES.map { prefix ->
            async(dispatcherManager.io) { probeRoute(prefix, originalUrl) }
        }.awaitAll()
    }

    private fun probeRoute(prefix: String, originalUrl: String): RouteProbe {
        val id = prefix.ifEmpty { "direct" }
        val requestStart = System.nanoTime()
        return try {
            val request = Request.Builder()
                .url(prefix + originalUrl)
                .header("Range", "bytes=0-$PROBE_RANGE_END")
                .build()
            val response = executeFollowingRedirects(probeClient, request)
                ?: return RouteProbe(prefix, id, false, 0.0, -1L)

            response.use { resp ->
                val ttfbMs = maxOf(1L, (System.nanoTime() - requestStart) / 1_000_000L)
                if (resp.code !in 200..299) {
                    return RouteProbe(prefix, id, false, 0.0, ttfbMs)
                }
                val contentType = resp.header("Content-Type").orEmpty()
                if (looksLikeErrorPage(contentType)) {
                    return RouteProbe(prefix, id, false, 0.0, ttfbMs)
                }
                val started = System.nanoTime()
                var firstBytes = ByteArray(0)
                val bytes = resp.body?.byteStream()?.use { input ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    var total = 0
                    while (total < PROBE_RANGE_SIZE) {
                        val read = input.read(buffer, 0, minOf(BUFFER_SIZE, PROBE_RANGE_SIZE - total))
                        if (read <= 0) break
                        if (firstBytes.isEmpty() && read > 0) {
                            firstBytes = buffer.copyOfRange(0, minOf(8, read))
                        }
                        total += read
                    }
                    total
                } ?: 0
                val elapsedMs = maxOf(1L, (System.nanoTime() - started) / 1_000_000L)
                // Some proxies disguise error pages as a binary content type; sniff the first
                // bytes as well so a "200 OK" HTML/JSON page is never mistaken for a good route.
                if (looksLikeBinaryErrorPage(firstBytes)) {
                    return RouteProbe(prefix, id, false, 0.0, ttfbMs)
                }
                val throughput = bytes.toDouble() * 1_000.0 / elapsedMs.toDouble()
                RouteProbe(prefix, id, true, throughput, ttfbMs)
            }
        } catch (e: Exception) {
            Timber.d(e, "Update probe failed for $id")
            RouteProbe(prefix, id, false, 0.0, -1L)
        }
    }

    /** Follows up to [MAX_REDIRECTS] 3xx responses manually and returns the final response. */
    private fun executeFollowingRedirects(
        client: OkHttpClient,
        request: Request,
        maxRedirects: Int = MAX_REDIRECTS,
    ): Response? {
        var current = request
        repeat(maxRedirects + 1) { attempt ->
            val response = client.newCall(current).execute()
            val location = response.header("Location")
            if (response.isRedirect && !location.isNullOrBlank() && attempt < maxRedirects) {
                response.close()
                val nextUrl = current.url.resolve(location) ?: return null
                current = current.newBuilder().url(nextUrl).build()
                return@repeat
            }
            return response
        }
        return null
    }

    private fun looksLikeErrorPage(contentType: String): Boolean {
        val lower = contentType.lowercase()
        return lower.contains("text/html") ||
            lower.contains("application/json") ||
            lower.contains("text/plain")
    }

    private fun looksLikeBinaryErrorPage(firstBytes: ByteArray): Boolean {
        if (firstBytes.isEmpty()) return false
        val head = String(firstBytes, Charsets.US_ASCII).trimStart().lowercase()
        return head.startsWith("<") ||
            head.startsWith("<!doctype") ||
            head.startsWith("{") ||
            head.startsWith("[")
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString(separator = "") { "%02x".format(it.toInt() and 0xff) }
    }

    private data class RouteProbe(
        val prefix: String,
        val id: String,
        val ok: Boolean,
        val throughputBytesPerSec: Double,
        val ttfbMs: Long,
    )

    companion object {
        private const val RELEASE_TAG = "webdav-latest"
        private const val RELEASE_DOWNLOAD_BASE_URL =
            "https://github.com/1939095794/android/releases/download/$RELEASE_TAG/"
        private const val VERSION_JSON_URL = RELEASE_DOWNLOAD_BASE_URL + "android-version.json"

        /** Candidate mirror prefixes, in the order mandated by WEBDAV_AUTOUPDATE_SPEC.md. */
        private val CANDIDATE_PREFIXES: List<String> = listOf(
            "",
            "https://gh-proxy.com/",
            "https://gh-proxy.org/",
            "https://xsadwsd.kdns.fr/",
            "https://github.ednovas.xyz/",
            "https://tvv.tw/",
            "https://ghproxy.imciel.com/",
            "https://fastgit.cc/",
            "https://ghfast.top/",
        )

        private const val PROBE_RANGE_END = 262_143L
        private const val PROBE_RANGE_SIZE = 262_144
        private const val PROBE_TIMEOUT_MS = 4_000L
        private const val MAX_REDIRECTS = 5
        private const val BUFFER_SIZE = 8 * 1024
        private const val DOWNLOAD_TEMP_FILE_NAME = "webdav-update.apk"
        private const val APK_MIME_TYPE = "application/vnd.android.package-archive"
    }
}
