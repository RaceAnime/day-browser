package com.daybrowser.app.engine

import android.content.ContentValues
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.daybrowser.app.data.BrowserSettings
import com.daybrowser.app.data.ProxyType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class DownloadStatus {
    QUEUED, DOWNLOADING, PAUSED, COMPLETED, FAILED, CANCELLED
}

data class DownloadTask(
    val id: String = UUID.randomUUID().toString(),
    val url: String,
    val fileName: String,
    val referer: String = "",
    val mimeType: String = "application/octet-stream",
    val totalBytes: Long = -1L,
    val downloadedBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val threads: Int = 8,
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val savedUri: Uri? = null,
    val error: String = "",
    val isHls: Boolean = false,
    val createdAt: Long = System.currentTimeMillis()
) {
    val progress: Float
        get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

/**
 * 100% original multi-threaded HTTP Range & HLS (.m3u8) download engine for Day Browser.
 * Supports up to 16 parallel chunks, pause/resume via .part files, retry backoff,
 * real-time speed/ETA, proxy routing, and MediaStore Downloads/DayBrowser saving.
 */
object DownloadEngine {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = mutableMapOf<String, Job>()
    private val pauseFlags = mutableMapOf<String, AtomicBoolean>()

    private val _tasks = MutableStateFlow<List<DownloadTask>>(emptyList())
    val tasks: StateFlow<List<DownloadTask>> = _tasks

    private const val UA = "Mozilla/5.0 (Android 15; Mobile; rv:136.0) Gecko/136.0 Firefox/136.0"

    fun enqueue(
        context: Context,
        url: String,
        suggestedName: String,
        referer: String = "",
        mimeType: String = "application/octet-stream",
        settings: BrowserSettings
    ): String {
        val cleanName = sanitizeName(suggestedName.ifBlank { guessFileName(url, null) })
        val isHls = url.contains(".m3u8", ignoreCase = true) || mimeType.contains("mpegurl", ignoreCase = true)
        val task = DownloadTask(
            url = url,
            fileName = cleanName,
            referer = referer,
            mimeType = mimeType.ifBlank { "application/octet-stream" },
            threads = settings.downloadThreads.coerceIn(1, 16),
            isHls = isHls
        )
        _tasks.update { listOf(task) + it }
        startTask(context.applicationContext, task.id, settings)
        return task.id
    }

    fun pause(id: String) {
        pauseFlags[id]?.set(true)
        jobs[id]?.cancel()
        updateTask(id) { it.copy(status = DownloadStatus.PAUSED, speedBytesPerSec = 0L) }
    }

    fun resume(context: Context, id: String, settings: BrowserSettings) {
        startTask(context.applicationContext, id, settings)
    }

    fun remove(context: Context, id: String) {
        pauseFlags[id]?.set(true)
        jobs[id]?.cancel()
        jobs.remove(id)
        pauseFlags.remove(id)
        File(context.cacheDir, "day_dl/$id").deleteRecursively()
        _tasks.update { list -> list.filterNot { it.id == id } }
    }

    private fun startTask(context: Context, id: String, settings: BrowserSettings) {
        val existing = _tasks.value.firstOrNull { it.id == id } ?: return
        if (settings.wifiOnlyDownloads && !isOnWifi(context)) {
            updateTask(id) { it.copy(status = DownloadStatus.PAUSED, error = "Waiting for Wi-Fi (Wi-Fi-only mode)") }
            return
        }
        val flag = AtomicBoolean(false)
        pauseFlags[id] = flag
        updateTask(id) { it.copy(status = DownloadStatus.DOWNLOADING, error = "") }

        jobs[id] = scope.launch {
            try {
                if (existing.isHls) {
                    downloadHls(context, existing, settings, flag)
                } else {
                    downloadHttp(context, existing, settings, flag)
                }
            } catch (e: Exception) {
                if (flag.get()) {
                    updateTask(id) { it.copy(status = DownloadStatus.PAUSED, speedBytesPerSec = 0L) }
                } else {
                    updateTask(id) {
                        it.copy(
                            status = DownloadStatus.FAILED,
                            speedBytesPerSec = 0L,
                            error = e.localizedMessage ?: "Download error"
                        )
                    }
                }
            }
        }
    }

    private suspend fun downloadHttp(
        context: Context,
        task: DownloadTask,
        settings: BrowserSettings,
        paused: AtomicBoolean
    ) = coroutineScope {
        val proxy = buildProxy(settings)
        val probe = probeRemote(task.url, task.referer, proxy)
        val total = probe.contentLength
        val finalName = sanitizeName(probe.fileName ?: task.fileName)
        val finalMime = probe.contentType ?: task.mimeType
        val workDir = File(context.cacheDir, "day_dl/${task.id}").apply { mkdirs() }

        updateTask(task.id) {
            it.copy(fileName = finalName, mimeType = finalMime, totalBytes = total)
        }

        val canMulti = probe.supportsRange && total > 512 * 1024L && task.threads > 1
        val threadCount = if (canMulti) task.threads.coerceIn(2, 16) else 1
        val downloaded = AtomicLong(0L)
        var lastTickTime = System.currentTimeMillis()
        var lastTickBytes = 0L

        fun reportProgress(delta: Long) {
            val nowBytes = downloaded.addAndGet(delta)
            val now = System.currentTimeMillis()
            val dt = now - lastTickTime
            if (dt >= 350L) {
                val speed = ((nowBytes - lastTickBytes) * 1000L) / dt.coerceAtLeast(1L)
                lastTickTime = now
                lastTickBytes = nowBytes
                updateTask(task.id) {
                    it.copy(downloadedBytes = nowBytes, speedBytesPerSec = speed.coerceAtLeast(0L))
                }
            }
        }

        if (canMulti) {
            val chunkSize = (total + threadCount - 1L) / threadCount
            val partFiles = (0 until threadCount).map { idx -> File(workDir, "part_$idx.bin") }
            val jobs = (0 until threadCount).map { idx ->
                async(Dispatchers.IO) {
                    val start = idx * chunkSize
                    val end = minOf(start + chunkSize - 1L, total - 1L)
                    if (start > end) return@async
                    val part = partFiles[idx]
                    val already = if (part.exists()) part.length() else 0L
                    val expected = (end - start) + 1L
                    if (already > 0L) reportProgress(already.coerceAtMost(expected))
                    if (already >= expected) return@async

                    downloadRangeWithRetry(
                        url = task.url,
                        referer = task.referer,
                        proxy = proxy,
                        target = part,
                        rangeStart = start + already,
                        rangeEnd = end,
                        append = already > 0L,
                        paused = paused,
                        onBytes = ::reportProgress
                    )
                }
            }
            jobs.awaitAll()
            if (paused.get()) return@coroutineScope

            val saved = saveToDownloads(context, finalName, finalMime) { out ->
                val buf = ByteArray(64 * 1024)
                partFiles.forEach { pf ->
                    if (pf.exists()) {
                        FileInputStream(pf).use { ins ->
                            var n: Int
                            while (ins.read(buf).also { n = it } != -1) out.write(buf, 0, n)
                        }
                    }
                }
            }
            workDir.deleteRecursively()
            updateTask(task.id) {
                it.copy(
                    status = DownloadStatus.COMPLETED,
                    downloadedBytes = total,
                    totalBytes = total,
                    speedBytesPerSec = 0L,
                    savedUri = saved
                )
            }
        } else {
            val single = File(workDir, "single.part")
            val already = if (single.exists() && probe.supportsRange) single.length() else 0L
            if (!probe.supportsRange && single.exists()) single.delete()
            if (already > 0L) reportProgress(already)

            val conn = openConn(task.url, task.referer, proxy).apply {
                if (already > 0L) setRequestProperty("Range", "bytes=$already-")
            }
            conn.connect()
            val code = conn.responseCode
            if (code !in 200..299 && code != 206) {
                conn.disconnect()
                error("Server returned HTTP $code")
            }
            val append = code == 206 && already > 0L
            FileOutputStream(single, append).use { fos ->
                BufferedInputStream(conn.inputStream, 64 * 1024).use { ins ->
                    val buf = ByteArray(64 * 1024)
                    while (!paused.get()) {
                        val n = ins.read(buf)
                        if (n == -1) break
                        fos.write(buf, 0, n)
                        reportProgress(n.toLong())
                    }
                }
            }
            conn.disconnect()
            if (paused.get()) return@coroutineScope

            val finalSize = single.length()
            val saved = saveToDownloads(context, finalName, finalMime) { out ->
                FileInputStream(single).use { ins -> ins.copyTo(out, 64 * 1024) }
            }
            workDir.deleteRecursively()
            updateTask(task.id) {
                it.copy(
                    status = DownloadStatus.COMPLETED,
                    downloadedBytes = finalSize,
                    totalBytes = finalSize,
                    speedBytesPerSec = 0L,
                    savedUri = saved
                )
            }
        }
    }

    private suspend fun downloadHls(
        context: Context,
        task: DownloadTask,
        settings: BrowserSettings,
        paused: AtomicBoolean
    ) = coroutineScope {
        val proxy = buildProxy(settings)
        val mediaPlaylistUrl = resolveBestHlsPlaylist(task.url, task.referer, proxy)
        val playlistText = fetchText(mediaPlaylistUrl, task.referer, proxy)
        val base = URL(mediaPlaylistUrl)
        val segments = playlistText.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { URL(base, it).toString() }

        if (segments.isEmpty()) error("No HLS video segments found in playlist")

        val workDir = File(context.cacheDir, "day_dl/${task.id}").apply { mkdirs() }
        val segFiles = segments.indices.map { File(workDir, "seg_%05d.ts".format(it)) }
        val doneCount = AtomicLong(0L)
        val bytesCount = AtomicLong(0L)
        var lastTime = System.currentTimeMillis()
        var lastBytes = 0L
        val sem = Semaphore(task.threads.coerceIn(2, 8))

        updateTask(task.id) { it.copy(totalBytes = segments.size.toLong(), downloadedBytes = 0L) }

        val jobs = segments.mapIndexed { idx, segUrl ->
            async(Dispatchers.IO) {
                sem.withPermit {
                    if (paused.get()) return@withPermit
                    val f = segFiles[idx]
                    if (!f.exists() || f.length() == 0L) {
                        var attempt = 0
                        while (true) {
                            try {
                                val conn = openConn(segUrl, task.referer, proxy)
                                conn.connect()
                                if (conn.responseCode !in 200..299) error("Segment HTTP ${conn.responseCode}")
                                conn.inputStream.use { ins ->
                                    FileOutputStream(f).use { fos ->
                                        val b = ins.copyTo(fos, 32 * 1024)
                                        bytesCount.addAndGet(b)
                                    }
                                }
                                conn.disconnect()
                                break
                            } catch (e: Exception) {
                                if (++attempt >= 3 || paused.get()) throw e
                            }
                        }
                    }
                    val d = doneCount.incrementAndGet()
                    val now = System.currentTimeMillis()
                    if (now - lastTime >= 350L || d == segments.size.toLong()) {
                        val bNow = bytesCount.get()
                        val spd = ((bNow - lastBytes) * 1000L) / (now - lastTime).coerceAtLeast(1L)
                        lastTime = now; lastBytes = bNow
                        updateTask(task.id) {
                            it.copy(downloadedBytes = d, totalBytes = segments.size.toLong(), speedBytesPerSec = spd.coerceAtLeast(0L))
                        }
                    }
                }
            }
        }
        jobs.awaitAll()
        if (paused.get()) return@coroutineScope

        val outName = sanitizeName(task.fileName.substringBeforeLast('.') + ".ts")
        val saved = saveToDownloads(context, outName, "video/mp2t") { out ->
            val buf = ByteArray(64 * 1024)
            segFiles.forEach { sf ->
                if (sf.exists()) {
                    FileInputStream(sf).use { ins ->
                        var n: Int
                        while (ins.read(buf).also { n = it } != -1) out.write(buf, 0, n)
                    }
                }
            }
        }
        workDir.deleteRecursively()
        updateTask(task.id) {
            it.copy(
                fileName = outName,
                status = DownloadStatus.COMPLETED,
                downloadedBytes = segments.size.toLong(),
                totalBytes = segments.size.toLong(),
                speedBytesPerSec = 0L,
                savedUri = saved
            )
        }
    }

    private fun resolveBestHlsPlaylist(url: String, referer: String, proxy: Proxy?): String {
        val text = fetchText(url, referer, proxy)
        if (!text.contains("#EXT-X-STREAM-INF")) return url
        val base = URL(url)
        var bestBw = -1L
        var bestUrl = url
        val lines = text.lines()
        for (i in lines.indices) {
            val l = lines[i].trim()
            if (l.startsWith("#EXT-X-STREAM-INF")) {
                val bw = Regex("BANDWIDTH=(\\d+)").find(l)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val next = lines.getOrNull(i + 1)?.trim().orEmpty()
                if (next.isNotEmpty() && !next.startsWith("#") && bw >= bestBw) {
                    bestBw = bw
                    bestUrl = URL(base, next).toString()
                }
            }
        }
        return bestUrl
    }

    private fun downloadRangeWithRetry(
        url: String,
        referer: String,
        proxy: Proxy?,
        target: File,
        rangeStart: Long,
        rangeEnd: Long,
        append: Boolean,
        paused: AtomicBoolean,
        onBytes: (Long) -> Unit
    ) {
        var cur = rangeStart
        var attempt = 0
        while (cur <= rangeEnd && !paused.get()) {
            try {
                val conn = openConn(url, referer, proxy).apply {
                    setRequestProperty("Range", "bytes=$cur-$rangeEnd")
                }
                conn.connect()
                val code = conn.responseCode
                if (code != 206 && code != 200) {
                    conn.disconnect()
                    error("HTTP $code on chunk")
                }
                FileOutputStream(target, append || cur > rangeStart).use { fos ->
                    BufferedInputStream(conn.inputStream, 64 * 1024).use { ins ->
                        val buf = ByteArray(64 * 1024)
                        while (!paused.get()) {
                            val n = ins.read(buf)
                            if (n == -1) break
                            val remaining = (rangeEnd - cur) + 1L
                            val toWrite = minOf(n.toLong(), remaining).toInt()
                            fos.write(buf, 0, toWrite)
                            cur += toWrite
                            onBytes(toWrite.toLong())
                            if (cur > rangeEnd) break
                        }
                    }
                }
                conn.disconnect()
                break
            } catch (e: Exception) {
                if (paused.get() || ++attempt >= 3) throw e
                Thread.sleep(600L * attempt)
            }
        }
    }

    private data class ProbeResult(
        val contentLength: Long,
        val supportsRange: Boolean,
        val contentType: String?,
        val fileName: String?
    )

    private fun probeRemote(url: String, referer: String, proxy: Proxy?): ProbeResult {
        return try {
            val conn = openConn(url, referer, proxy).apply { requestMethod = "HEAD" }
            conn.connect()
            val len = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
            val accept = conn.getHeaderField("Accept-Ranges")?.contains("bytes", ignoreCase = true) == true
            val disp = conn.getHeaderField("Content-Disposition")
            val ctype = conn.contentType?.substringBefore(';')?.trim()
            conn.disconnect()
            if (len > 0 && accept) {
                ProbeResult(len, true, ctype, guessFileName(url, disp))
            } else {
                // Fallback Range: bytes=0-0 probe for servers that ignore HEAD
                val c2 = openConn(url, referer, proxy).apply {
                    setRequestProperty("Range", "bytes=0-0")
                }
                c2.connect()
                val cr = c2.getHeaderField("Content-Range")
                val totalFromRange = cr?.substringAfter('/')?.trim()?.toLongOrNull() ?: -1L
                val is206 = c2.responseCode == 206
                val d2 = c2.getHeaderField("Content-Disposition") ?: disp
                val ct2 = c2.contentType?.substringBefore(';')?.trim() ?: ctype
                c2.disconnect()
                ProbeResult(
                    if (totalFromRange > 0) totalFromRange else len,
                    is206 && totalFromRange > 0,
                    ct2,
                    guessFileName(url, d2)
                )
            }
        } catch (_: Exception) {
            ProbeResult(-1L, false, null, guessFileName(url, null))
        }
    }

    private fun openConn(url: String, referer: String, proxy: Proxy?): HttpURLConnection {
        val raw = URL(url)
        val conn = (if (proxy != null) raw.openConnection(proxy) else raw.openConnection()) as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 20_000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", UA)
        if (referer.isNotBlank()) conn.setRequestProperty("Referer", referer)
        return conn
    }

    private fun fetchText(url: String, referer: String, proxy: Proxy?): String {
        val conn = openConn(url, referer, proxy)
        conn.connect()
        val txt = conn.inputStream.bufferedReader().use { it.readText() }
        conn.disconnect()
        return txt
    }

    private fun buildProxy(settings: BrowserSettings): Proxy? {
        if (!settings.proxyEnabled || settings.proxyHost.isBlank()) return null
        val type = if (settings.proxyType == ProxyType.SOCKS5) Proxy.Type.SOCKS else Proxy.Type.HTTP
        return Proxy(type, InetSocketAddress(settings.proxyHost, settings.proxyPort))
    }

    private fun saveToDownloads(context: Context, name: String, mime: String, writer: (OutputStream) -> Unit): Uri? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mime.ifBlank { "application/octet-stream" })
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/DayBrowser")
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
            context.contentResolver.openOutputStream(uri)?.use(writer)
            uri
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "DayBrowser").apply { mkdirs() }
            val out = File(dir, name)
            FileOutputStream(out).use(writer)
            Uri.fromFile(out)
        }
    }

    private fun guessFileName(url: String, disposition: String?): String {
        if (!disposition.isNullOrBlank()) {
            val match = Regex("""filename\*?=(?:UTF-8'')?"?([^";]+)"?""", RegexOption.IGNORE_CASE).find(disposition)
            val n = match?.groupValues?.get(1)?.trim()
            if (!n.isNullOrBlank()) return n
        }
        val fromPath = url.substringBefore('?').substringBefore('#').substringAfterLast('/')
        return if (fromPath.isNotBlank() && fromPath.length <= 80) fromPath else "daybrowser_${System.currentTimeMillis() % 100000}.bin"
    }

    private fun sanitizeName(name: String): String =
        name.replace(Regex("[^A-Za-z0-9._() -]"), "_").trim().ifBlank { "download.bin" }

    private fun isOnWifi(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    private fun updateTask(id: String, transform: (DownloadTask) -> DownloadTask) {
        _tasks.update { list -> list.map { if (it.id == id) transform(it) else it } }
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 0) return "—"
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return "%.1f KB".format(kb)
        val mb = kb / 1024.0
        if (mb < 1024) return "%.2f MB".format(mb)
        return "%.2f GB".format(mb / 1024.0)
    }
}
