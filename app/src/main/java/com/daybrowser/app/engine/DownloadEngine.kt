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
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

enum class DownloadStatus {
    QUEUED, DOWNLOADING, PAUSED, COMPLETED, FAILED, CANCELLED
}

data class DownloadTask(
    val id: String = UUID.randomUUID().toString(),
    val url: String,
    val fileName: String,
    val referer: String = "",
    val origin: String = "",
    val cookie: String = "",
    val mimeType: String = "application/octet-stream",
    val totalBytes: Long = -1L,
    val downloadedBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val threads: Int = 8,
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val savedUri: Uri? = null,
    val error: String = "",
    val isHls: Boolean = false,
    val hlsBytes: Long = 0L,
    val thumbnailUrl: String = "",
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
        settings: BrowserSettings,
        origin: String = "",
        cookie: String = "",
        thumbnailUrl: String = ""
    ): String {
        val cleanName = sanitizeName(suggestedName.ifBlank { guessFileName(url, null) })
        val isHls = url.contains(".m3u8", ignoreCase = true) || mimeType.contains("mpegurl", ignoreCase = true)
        val task = DownloadTask(
            url = url,
            fileName = cleanName,
            referer = referer,
            origin = origin,
            cookie = cookie,
            mimeType = mimeType.ifBlank { "application/octet-stream" },
            threads = settings.downloadThreads.coerceIn(1, 16),
            isHls = isHls,
            thumbnailUrl = thumbnailUrl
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
        val probe = probeRemote(task, proxy)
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
                        task = task,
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

            val conn = openConnWithRedirects(task.url, task, proxy, extraHeaders = if (already > 0L) mapOf("Range" to "bytes=$already-") else emptyMap())
            val code = conn.responseCode
            if (code !in 200..299 && code != 206) {
                conn.disconnect()
                error("Server returned HTTP $code")
            }
            val ct = conn.contentType.orEmpty().lowercase()
            if (ct.contains("text/html")) {
                conn.disconnect()
                error("Server returned an HTML page instead of media (expired link or blocked request)")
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
        val mediaPlaylistUrl = resolveBestHlsPlaylist(task.url, task, proxy)
        val playlistText = fetchText(mediaPlaylistUrl, task, proxy)
        if (!playlistText.trimStart().startsWith("#EXTM3U")) {
            error("Invalid HLS playlist (server returned HTML or expired token)")
        }
        val base = URL(mediaPlaylistUrl)

        var aesKeyBytes: ByteArray? = null
        var mediaSeq = 0L
        var explicitIv: ByteArray? = null
        var initMapUrl: String? = null
        val segments = mutableListOf<String>()

        for (rawLine in playlistText.lines()) {
            val l = rawLine.trim()
            if (l.isEmpty()) continue
            when {
                l.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                    mediaSeq = l.substringAfter(':').trim().toLongOrNull() ?: 0L
                }
                l.startsWith("#EXT-X-KEY:") -> {
                    if (l.contains("METHOD=SAMPLE-AES", true) || l.contains("urn:uuid:", true)) {
                        error("DRM-protected HLS stream — cannot download")
                    }
                    if (l.contains("METHOD=AES-128", true)) {
                        val keyUri = Regex("""URI="([^"]+)"""").find(l)?.groupValues?.get(1)
                        if (!keyUri.isNullOrBlank()) {
                            aesKeyBytes = fetchBytes(URL(base, keyUri).toString(), task, proxy)
                        }
                        val ivHex = Regex("""IV=0x([0-9a-fA-F]+)""").find(l)?.groupValues?.get(1)
                        explicitIv = ivHex?.let { hexToBytes(it.padStart(32, '0')) }
                    } else if (l.contains("METHOD=NONE", true)) {
                        aesKeyBytes = null
                        explicitIv = null
                    }
                }
                l.startsWith("#EXT-X-MAP:") -> {
                    val mapUri = Regex("""URI="([^"]+)"""").find(l)?.groupValues?.get(1)
                    if (!mapUri.isNullOrBlank()) initMapUrl = URL(base, mapUri).toString()
                }
                !l.startsWith("#") -> {
                    segments.add(URL(base, l).toString())
                }
            }
        }

        if (segments.isEmpty()) error("No HLS video segments found in playlist")

        val workDir = File(context.cacheDir, "day_dl/${task.id}").apply { mkdirs() }
        val initFile = initMapUrl?.let { File(workDir, "init.mp4") }
        if (initMapUrl != null && initFile != null) {
            runCatching { initFile.writeBytes(fetchBytes(initMapUrl!!, task, proxy)) }
        }

        val segFiles = segments.indices.map { File(workDir, "seg_%05d.ts".format(it)) }
        val doneCount = AtomicLong(0L)
        val bytesCount = AtomicLong(0L)
        var lastTime = System.currentTimeMillis()
        var lastBytes = 0L
        val sem = Semaphore(task.threads.coerceIn(2, 8))

        updateTask(task.id) { it.copy(totalBytes = segments.size.toLong(), downloadedBytes = 0L, hlsBytes = 0L) }

        val jobs = segments.mapIndexed { idx, segUrl ->
            async(Dispatchers.IO) {
                sem.withPermit {
                    if (paused.get()) return@withPermit
                    val f = segFiles[idx]
                    if (!f.exists() || f.length() == 0L) {
                        var attempt = 0
                        while (true) {
                            try {
                                val raw = fetchBytes(segUrl, task, proxy)
                                val data = if (aesKeyBytes != null) {
                                    val iv = explicitIv ?: seqToIv(mediaSeq + idx)
                                    val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                                    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKeyBytes, "AES"), IvParameterSpec(iv))
                                    cipher.doFinal(raw)
                                } else raw
                                f.writeBytes(data)
                                bytesCount.addAndGet(data.size.toLong())
                                break
                            } catch (e: Exception) {
                                if (++attempt >= 3 || paused.get()) throw e
                                Thread.sleep(500L * attempt)
                            }
                        }
                    } else {
                        bytesCount.addAndGet(f.length())
                    }
                    val d = doneCount.incrementAndGet()
                    val now = System.currentTimeMillis()
                    if (now - lastTime >= 350L || d == segments.size.toLong()) {
                        val bNow = bytesCount.get()
                        val spd = ((bNow - lastBytes) * 1000L) / (now - lastTime).coerceAtLeast(1L)
                        lastTime = now; lastBytes = bNow
                        updateTask(task.id) {
                            it.copy(
                                downloadedBytes = d,
                                totalBytes = segments.size.toLong(),
                                hlsBytes = bNow,
                                speedBytesPerSec = spd.coerceAtLeast(0L)
                            )
                        }
                    }
                }
            }
        }
        jobs.awaitAll()
        if (paused.get()) return@coroutineScope

        val ext = if (initFile != null && initFile.exists()) ".mp4" else ".ts"
        val outMime = if (ext == ".mp4") "video/mp4" else "video/mp2t"
        val outName = sanitizeName(task.fileName.substringBeforeLast('.') + ext)
        val totalWritten = bytesCount.get() + (initFile?.takeIf { it.exists() }?.length() ?: 0L)
        if (totalWritten < 1024L) {
            workDir.deleteRecursively()
            error("Downloaded HLS stream was empty ($totalWritten B) — link may require login or expired")
        }
        val saved = saveToDownloads(context, outName, outMime) { out ->
            val buf = ByteArray(64 * 1024)
            if (initFile != null && initFile.exists()) {
                FileInputStream(initFile).use { ins ->
                    var n: Int
                    while (ins.read(buf).also { n = it } != -1) out.write(buf, 0, n)
                }
            }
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
                mimeType = outMime,
                status = DownloadStatus.COMPLETED,
                downloadedBytes = segments.size.toLong(),
                totalBytes = segments.size.toLong(),
                hlsBytes = totalWritten,
                speedBytesPerSec = 0L,
                savedUri = saved
            )
        }
    }

    private fun resolveBestHlsPlaylist(url: String, task: DownloadTask, proxy: Proxy?): String {
        val text = fetchText(url, task, proxy)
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
        task: DownloadTask,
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
                val conn = openConnWithRedirects(task.url, task, proxy, mapOf("Range" to "bytes=$cur-$rangeEnd"))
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

    private fun probeRemote(task: DownloadTask, proxy: Proxy?): ProbeResult {
        return try {
            val conn = openConnWithRedirects(task.url, task, proxy, method = "HEAD")
            val len = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
            val accept = conn.getHeaderField("Accept-Ranges")?.contains("bytes", ignoreCase = true) == true
            val disp = conn.getHeaderField("Content-Disposition")
            val ctype = conn.contentType?.substringBefore(';')?.trim()
            conn.disconnect()
            if (len > 0 && accept) {
                ProbeResult(len, true, ctype, guessFileName(task.url, disp))
            } else {
                val c2 = openConnWithRedirects(task.url, task, proxy, mapOf("Range" to "bytes=0-0"))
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
                    guessFileName(task.url, d2)
                )
            }
        } catch (_: Exception) {
            ProbeResult(-1L, false, null, guessFileName(task.url, null))
        }
    }

    private fun openConnWithRedirects(
        startUrl: String,
        task: DownloadTask,
        proxy: Proxy?,
        extraHeaders: Map<String, String> = emptyMap(),
        method: String = "GET"
    ): HttpURLConnection {
        var cur = startUrl
        var hops = 0
        while (hops < 8) {
            val raw = URL(cur)
            val conn = (if (proxy != null) raw.openConnection(proxy) else raw.openConnection()) as HttpURLConnection
            conn.requestMethod = method
            conn.connectTimeout = 15_000
            conn.readTimeout = 25_000
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("User-Agent", UA)
            if (task.referer.isNotBlank()) conn.setRequestProperty("Referer", task.referer)
            if (task.origin.isNotBlank()) conn.setRequestProperty("Origin", task.origin)
            if (task.cookie.isNotBlank()) conn.setRequestProperty("Cookie", task.cookie)
            extraHeaders.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            conn.connect()
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) error("Redirect without Location header")
                cur = URL(raw, loc).toString()
                hops++
                continue
            }
            return conn
        }
        error("Too many HTTP redirects")
    }

    private fun fetchText(url: String, task: DownloadTask, proxy: Proxy?): String {
        val conn = openConnWithRedirects(url, task, proxy)
        val txt = conn.inputStream.bufferedReader().use { it.readText() }
        conn.disconnect()
        return txt
    }

    private fun fetchBytes(url: String, task: DownloadTask, proxy: Proxy?): ByteArray {
        val conn = openConnWithRedirects(url, task, proxy)
        if (conn.responseCode !in 200..299) {
            conn.disconnect()
            error("Segment HTTP ${conn.responseCode}")
        }
        val bytes = conn.inputStream.use { it.readBytes() }
        conn.disconnect()
        return bytes
    }

    private fun seqToIv(seq: Long): ByteArray {
        val iv = ByteArray(16)
        var v = seq
        for (i in 15 downTo 8) {
            iv[i] = (v and 0xff).toByte()
            v = v ushr 8
        }
        return iv
    }

    private fun hexToBytes(hex: String): ByteArray {
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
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
