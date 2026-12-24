package com.x8bit.bitwarden.data.platform.manager.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.bitwarden.core.data.manager.dispatcher.DispatcherManager
import com.bitwarden.network.service.DownloadService
import com.x8bit.bitwarden.BuildConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import timber.log.Timber
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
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
    private val progressManager: UpdateProgressManager,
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

    /**
     * Dedicated client for the APK download, deliberately decoupled from the shared 10s client:
     * a 274 MB download over a slow mirror can easily idle more than 10s between reads, which used
     * to raise `SocketTimeoutException` mid-file and discard the whole download. Redirects are
     * followed manually so every segment can reuse [executeFollowingRedirects]. Read timeout is
     * relaxed to 60s (fatal stalls still surface) and the total call timeout is disabled.
     */
    private val downloadClient: OkHttpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(DOWNLOAD_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(DOWNLOAD_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .writeTimeout(DOWNLOAD_WRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .callTimeout(0L, TimeUnit.MILLISECONDS)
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

    override suspend fun downloadAndInstall(
        info: AppUpdateInfo,
        onProgress: (DownloadProgress) -> Unit,
    ): UpdateInstallResult = withContext(dispatcherManager.io) {
        progressManager.markStarted()
        val result = try {
            val tempFile = File(context.cacheDir, DOWNLOAD_TEMP_FILE_NAME)
            val cachedApkFile = verifiedDownloadedApkOrNull(info = info, file = tempFile)
            if (cachedApkFile != null) {
                // The APK was already fully downloaded and verified, but the user never
                // completed the system install (cancelled installer / process death / missing
                // install permission). Reuse it instead of downloading it all over again.
                Timber.i("Reusing verified update APK for ${info.versionName}")
                pendingApkFile = cachedApkFile
                val completed = DownloadProgress(
                    bytesDownloaded = info.size,
                    totalBytes = info.size,
                    percent = 100,
                )
                onProgress(completed)
                progressManager.updateProgress(completed)
                val installResult = startInstall(cachedApkFile)
                progressManager.markFinished(installResult)
                return@withContext installResult
            }
            val originalUrl = RELEASE_DOWNLOAD_BASE_URL + info.assetName
            // Probe all candidate routes concurrently, then try them in throughput order so the
            // segmented download prefers the fastest working mirror.
            val routes = probeRoutes(originalUrl).sortedByDescending { it.throughputBytesPerSec }
            val orderedPrefixes = routes.filter { it.ok }.map { it.prefix }
            // Keep unprobed (but configured) routes as a last resort.
            val allPrefixes = (orderedPrefixes + CANDIDATE_PREFIXES).distinct()
            if (allPrefixes.isEmpty()) {
                UpdateInstallResult.Failure("没有可用的下载线路")
            } else {
                // Mirrors that proved too slow mid-transfer are skipped for the rest of this run.
                val slowPrefixes = ConcurrentHashMap.newKeySet<String>()
                var lastError: String? = null
                var outcome: UpdateInstallResult? = null
                for (prefix in allPrefixes) {
                    if (prefix in slowPrefixes) continue
                    try {
                        val url = prefix + originalUrl
                        val reporter = ProgressReporter(info.size) { progress ->
                            onProgress(progress)
                            progressManager.updateProgress(progress)
                        }
                        // Watchdog: if measured throughput stays below the threshold for several
                        // consecutive checks, abort this route and let the loop pick the next one
                        // instead of hanging indefinitely on a stalled mirror.
                        val abort = AtomicBoolean(false)
                        val watchdog = launch(dispatcherManager.io) {
                            var lastBytes = reporter.current()
                            var lastTimeMs = System.currentTimeMillis()
                            var slowChecks = 0
                            while (isActive && !abort.get()) {
                                delay(SPEED_CHECK_INTERVAL_MS)
                                val nowBytes = reporter.current()
                                val nowTimeMs = System.currentTimeMillis()
                                val elapsedMs = maxOf(1L, nowTimeMs - lastTimeMs)
                                val speedBps = (nowBytes - lastBytes) * 1000L / elapsedMs
                                lastBytes = nowBytes
                                lastTimeMs = nowTimeMs
                                if (nowBytes >= MIN_BYTES_BEFORE_SPEED_CHECK &&
                                    speedBps < SLOW_SPEED_THRESHOLD_BYTES_PER_SEC
                                ) {
                                    slowChecks++
                                    if (slowChecks >= SLOW_CHECK_COUNT) {
                                        Timber.w("Route $prefix too slow ($speedBps B/s); switching route")
                                        abort.set(true)
                                        slowPrefixes.add(prefix)
                                    }
                                } else {
                                    slowChecks = 0
                                }
                            }
                        }
                        val downloaded = try {
                            downloadApk(url, tempFile, info, reporter, abort)
                        } finally {
                            watchdog.cancel()
                        }
                        if (abort.get() || !downloaded) {
                            lastError = if (abort.get()) "线路速度过慢：$url" else "下载失败：$url"
                            Timber.w(lastError)
                            tempFile.delete()
                            continue
                        }

                        val actualSha256 = sha256(tempFile)
                        if (!actualSha256.equals(info.sha256, ignoreCase = true)) {
                            lastError = "SHA256 校验失败，已丢弃下载文件"
                            Timber.w("$lastError expected=${info.sha256} actual=$actualSha256")
                            tempFile.delete()
                            continue
                        }

                        pendingApkFile = tempFile
                        outcome = startInstall(tempFile)
                        break
                    } catch (e: Exception) {
                        lastError = "下载失败：${e.message ?: "未知错误"}"
                        Timber.w(e, "Update download failed on route $prefix")
                        tempFile.delete()
                    }
                }
                outcome ?: UpdateInstallResult.Failure(lastError ?: "下载失败")
            }
        } catch (e: Exception) {
            Timber.w(e, "Update download/install failed")
            UpdateInstallResult.Failure(e.message ?: "更新失败")
        }
        progressManager.markFinished(result)
        result
    }

    override fun enqueueBackgroundDownload(info: AppUpdateInfo) {
        try {
            progressManager.markStarted()
            val request = OneTimeWorkRequestBuilder<UpdateDownloadWorker>()
                .setInputData(
                    workDataOf(
                        UpdateDownloadWorker.KEY_BUILD_NUMBER to info.buildNumber,
                        UpdateDownloadWorker.KEY_VERSION_NAME to info.versionName,
                        UpdateDownloadWorker.KEY_NOTES to info.notes,
                        UpdateDownloadWorker.KEY_ASSET_NAME to info.assetName,
                        UpdateDownloadWorker.KEY_SHA256 to info.sha256,
                        UpdateDownloadWorker.KEY_SIZE to info.size,
                    ),
                )
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                UpdateDownloadWorker.UNIQUE_WORK_NAME,
                ExistingWorkPolicy.KEEP,
                request,
            )
        } catch (e: Exception) {
            Timber.w(e, "Failed to enqueue background update download")
            progressManager.markFinished(UpdateInstallResult.Failure("无法启动后台下载"))
        }
    }

    override fun cancelBackgroundDownload() {
        try {
            WorkManager.getInstance(context).cancelUniqueWork(UpdateDownloadWorker.UNIQUE_WORK_NAME)
        } catch (e: Exception) {
            Timber.w(e, "Failed to cancel background update download")
        }
    }

    override fun installPendingApk(): UpdateInstallResult {
        // Process death clears the in-memory reference, but the verified APK still lives in
        // cacheDir — fall back to it so the user does not have to download it again.
        val file = pendingApkFile?.takeIf { it.isFile }
            ?: File(context.cacheDir, DOWNLOAD_TEMP_FILE_NAME)
                .takeIf { it.isFile && it.length() > 0L }
            ?: return UpdateInstallResult.Failure("安装包不存在，请重新下载")
        return startInstall(file)
    }

    /**
     * Returns [file] when it already exists, has the expected size (when known) and matches the
     * SHA256 published in version.json, i.e. a previously downloaded update that was never
     * installed.
     */
    private fun verifiedDownloadedApkOrNull(info: AppUpdateInfo, file: File): File? {
        if (!file.isFile) return null
        if (info.size > 0 && file.length() != info.size) return null
        return try {
            if (sha256(file).equals(info.sha256, ignoreCase = true)) file else null
        } catch (e: Exception) {
            Timber.w(e, "Failed to verify cached update APK")
            null
        }
    }

    override fun canRequestPackageInstalls(): Boolean = try {
        context.packageManager.canRequestPackageInstalls()
    } catch (e: Exception) {
        Timber.w(e, "Failed to check install permission")
        false
    }

    /**
     * Downloads the APK to [file]: segmented when the server honours `Range`, otherwise a single
     * resumable connection. Returns `true` only when the whole file was written.
     */
    private suspend fun downloadApk(
        url: String,
        file: File,
        info: AppUpdateInfo,
        reporter: ProgressReporter,
        abort: AtomicBoolean,
    ): Boolean {
        val size = info.size
        if (size <= MIN_MULTIPART_SIZE || !supportsRange(url)) {
            return downloadSingleConnection(url, file, size, reporter, abort)
        }
        return downloadMultipart(url, file, size, reporter, abort)
    }

    /** Probes the endpoint with `Range: bytes=0-0`; only a `206` + `Content-Range` qualifies. */
    private fun supportsRange(url: String): Boolean = try {
        val request = Request.Builder().url(url).header("Range", "bytes=0-0").build()
        executeFollowingRedirects(downloadClient, request)?.use { response ->
            response.code == 206 && !response.header("Content-Range").isNullOrBlank()
        } ?: false
    } catch (e: Exception) {
        Timber.d(e, "Range probe failed; falling back to single connection")
        false
    }

    /**
     * Segmented download: [PART_COUNT] coroutines each `seek()` to its own byte range of the same
     * file and write only that range, so no two segments overlap. Progress from every segment is
     * aggregated by the shared [reporter]. A segment that fails is retried from its own offset.
     */
    private suspend fun downloadMultipart(
        url: String,
        file: File,
        size: Long,
        reporter: ProgressReporter,
        abort: AtomicBoolean,
    ): Boolean = coroutineScope {
        // Pre-size the file so stale bytes from a previous, larger build cannot survive and break
        // the checksum; each segment then overwrites exactly its own interval.
        try {
            RandomAccessFile(file, "rw").use { it.setLength(size) }
        } catch (e: Exception) {
            Timber.w(e, "Failed to pre-size download file")
            return@coroutineScope false
        }
        val partSize = (size + PART_COUNT - 1) / PART_COUNT
        (0 until PART_COUNT.toLong()).map { index ->
            async(dispatcherManager.io) {
                if (abort.get()) return@async false
                val start = index * partSize
                if (start >= size) {
                    true
                } else {
                    val end = minOf(start + partSize - 1, size - 1)
                    downloadPart(url, file, start, end, reporter, abort)
                }
            }
        }.awaitAll().all { it }
    }

    /** Downloads one byte range, resuming from [written] bytes if a retry is needed. */
    private fun downloadPart(
        url: String,
        file: File,
        start: Long,
        end: Long,
        reporter: ProgressReporter,
        abort: AtomicBoolean,
    ): Boolean {
        var written = 0L
        repeat(MAX_PART_RETRIES) { attempt ->
            if (abort.get()) return false
            val rangeStart = start + written
            if (rangeStart > end) return true
            val request = Request.Builder()
                .url(url)
                .header("Range", "bytes=$rangeStart-$end")
                .build()
            val response = try {
                executeFollowingRedirects(downloadClient, request)
            } catch (e: Exception) {
                Timber.d(e, "Segment $start-$end attempt $attempt failed")
                null
            }
            if (response == null) return@repeat
            response.use { resp ->
                val contentRange = resp.header("Content-Range").orEmpty()
                if (resp.code != 206 ||
                    !contentRange.startsWith("bytes $rangeStart-")
                ) {
                    Timber.d("Unexpected segment response ${resp.code} $contentRange")
                    return@use
                }
                val input = resp.body?.byteStream() ?: return@use
                try {
                    RandomAccessFile(file, "rw").use { raf ->
                        raf.seek(rangeStart)
                        val buffer = ByteArray(BUFFER_SIZE)
                        while (true) {
                            if (abort.get()) return false
                            val read = input.read(buffer)
                            if (read <= 0) break
                            raf.write(buffer, 0, read)
                            written += read
                            reporter.add(read.toLong())
                        }
                    }
                } catch (e: Exception) {
                    Timber.d(e, "Segment write failed at $rangeStart")
                }
            }
            if (start + written > end) return true
        }
        val ok = start + written > end
        if (!ok) Timber.w("Segment $start-$end failed after $MAX_PART_RETRIES retries")
        return ok
    }

    /**
     * Single-connection download with byte-range resume: if [file] already holds [existing]
     * bytes, request only the remainder and append. A server that ignores the Range (HTTP 200)
     * is handled by restarting from zero instead of appending.
     */
    private fun downloadSingleConnection(
        url: String,
        file: File,
        expectedSize: Long,
        reporter: ProgressReporter,
        abort: AtomicBoolean,
    ): Boolean {
        var existing = if (file.exists()) file.length() else 0L
        if (expectedSize > 0 && existing > expectedSize) {
            if (!file.delete()) Timber.w("Failed to delete oversized stale download")
            existing = 0L
        }
        reporter.add(existing)
        val request = if (existing > 0L) {
            Request.Builder().url(url).header("Range", "bytes=$existing-").build()
        } else {
            Request.Builder().url(url).build()
        }
        val response = try {
            executeFollowingRedirects(downloadClient, request)
        } catch (e: Exception) {
            Timber.d(e, "Single-connection download failed")
            null
        } ?: return false
        response.use { resp ->
            if (resp.code !in 200..299) {
                Timber.w("Download HTTP ${resp.code}")
                return false
            }
            val append = existing > 0L && resp.code == 206
            if (existing > 0L && resp.code == 200) {
                // The mirror ignored Range; start over instead of corrupting the file.
                Timber.d("Mirror ignored Range; restarting download")
            }
            val input = resp.body?.byteStream() ?: return false
            FileOutputStream(file, append).use { output ->
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    if (abort.get()) return false
                    val read = input.read(buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                    reporter.add(read.toLong())
                }
            }
        }
        return true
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
        repeat(maxRedirects + 1) {
            val response = client.newCall(current).execute()
            val location = response.header("Location")
            if (response.isRedirect && !location.isNullOrBlank() && it < maxRedirects) {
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

    /** Thread-safe progress accumulator that throttles callbacks to >=1% or >=512 KB. */
    private class ProgressReporter(
        private val totalBytes: Long,
        private val onProgress: (DownloadProgress) -> Unit,
    ) {
        private val accumulated = AtomicLong(0L)
        private val lastNotifiedBytes = AtomicLong(0L)

        /** Total bytes written so far, sampled by the speed watchdog. */
        fun current(): Long = accumulated.get()

        fun add(bytes: Long) {
            if (bytes <= 0) return
            val now = accumulated.addAndGet(bytes)
            val last = lastNotifiedBytes.get()
            val nowPercent = percent(now)
            val lastPercent = percent(last)
            if (now - last >= NOTIFY_BYTES || nowPercent - lastPercent >= 1) {
                if (lastNotifiedBytes.compareAndSet(last, now)) {
                    onProgress(DownloadProgress(now, totalBytes, nowPercent))
                }
            }
        }

        private fun percent(bytes: Long): Int = if (totalBytes > 0) {
            ((bytes * 100L) / totalBytes).coerceAtMost(100L).toInt()
        } else {
            0
        }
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
        internal const val RELEASE_DOWNLOAD_BASE_URL =
            "https://github.com/1939095794/android/releases/download/$RELEASE_TAG/"
        private const val VERSION_JSON_URL = RELEASE_DOWNLOAD_BASE_URL + "android-version.json"

        /** Candidate mirror prefixes, in the order mandated by WEBDAV_AUTOUPDATE_SPEC.md. */
        internal val CANDIDATE_PREFIXES: List<String> = listOf(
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
        private const val DOWNLOAD_CONNECT_TIMEOUT_MS = 15_000L
        private const val DOWNLOAD_READ_TIMEOUT_MS = 60_000L
        private const val DOWNLOAD_WRITE_TIMEOUT_MS = 60_000L
        private const val MAX_REDIRECTS = 5
        private const val BUFFER_SIZE = 8 * 1024
        private const val PART_COUNT = 8
        private const val MIN_MULTIPART_SIZE = 8L * 1024L * 1024L
        private const val MAX_PART_RETRIES = 3
        private const val NOTIFY_BYTES = 512L * 1024L
        private const val SPEED_CHECK_INTERVAL_MS = 5_000L
        private const val SLOW_SPEED_THRESHOLD_BYTES_PER_SEC = 40L * 1024L
        private const val SLOW_CHECK_COUNT = 3
        private const val MIN_BYTES_BEFORE_SPEED_CHECK = 256L * 1024L
        private const val DOWNLOAD_TEMP_FILE_NAME = "webdav-update.apk"
        private const val APK_MIME_TYPE = "application/vnd.android.package-archive"
    }
}
