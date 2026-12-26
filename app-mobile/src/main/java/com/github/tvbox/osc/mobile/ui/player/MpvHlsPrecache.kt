package com.github.tvbox.osc.mobile.ui.player

import android.content.Context
import com.github.tvbox.osc.util.M3u8
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * MPV 下一集预缓存：宿主预下载 HLS 前段分片（预算内）到缓存目录，
 * 生成本地清单（已下载分片指本地文件，其余指远程绝对地址），
 * 切集时 MPV 直接播 file:// 本地清单，首帧不走网络。
 *
 * 与 EXO 的 Media3 缓存池互不相通；非 HLS / 直播 / 拉取失败直接放弃，
 * 播放回退原地址，绝不阻断。清单先过 M3u8.purifyLocked 去广告段，
 * 避免本地清单绕过去广告拦截器。
 */
object MpvHlsPrecache {
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "mpv-hls-precache").apply { isDaemon = true }
    }
    private val cancelled = AtomicBoolean(false)

    private fun dirFor(context: Context, episodeKey: String): File {
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(episodeKey.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(context.cacheDir, "${NextEpisodePrecacheBridge.DIRECTORY}/mpv/$hash")
    }

    fun localPlaylist(context: Context, episodeKey: String?): File? {
        if (episodeKey.isNullOrBlank()) return null
        val file = File(dirFor(context, episodeKey), "playlist.m3u8")
        return file.takeIf { it.isFile && it.length() > 0 }
    }

    fun cachedBytes(context: Context, episodeKey: String?): Long {
        if (episodeKey.isNullOrBlank()) return 0L
        val dir = dirFor(context, episodeKey)
        if (!dir.isDirectory) return 0L
        return dir.listFiles()?.filter { it.isFile && it.name != "playlist.m3u8" }
            ?.sumOf { it.length() } ?: 0L
    }

    fun evict(context: Context, episodeKey: String?) {
        if (episodeKey.isNullOrBlank()) return
        runCatching { dirFor(context, episodeKey).deleteRecursively() }
    }

    fun stop() = cancelled.set(true)

    fun start(
        context: Context,
        episodeKey: String,
        url: String,
        headers: Map<String, String>,
        maxBytes: Long,
        onProgress: (String, Long) -> Unit,
        onCompleted: (String, Long) -> Unit,
        onFailed: (String, String) -> Unit,
    ) {
        cancelled.set(false)
        val appContext = context.applicationContext
        executor.execute {
            val result = runCatching {
                precache(appContext, episodeKey, url, headers, maxBytes, onProgress)
            }
            val bytes = result.getOrNull() ?: 0L
            if (bytes > 0) onCompleted(episodeKey, bytes)
            else onFailed(episodeKey, result.exceptionOrNull()?.message ?: "mpv_precache_empty")
        }
    }

    private fun precache(
        context: Context,
        episodeKey: String,
        url: String,
        headers: Map<String, String>,
        maxBytes: Long,
        onProgress: (String, Long) -> Unit,
    ): Long {
        var target = url
        var text = fetchText(target, headers) ?: return 0L
        if (text.contains("#EXT-X-STREAM-INF")) {
            val variant = pickVariant(text) ?: return 0L
            target = resolve(target, variant)
            text = fetchText(target, headers) ?: return 0L
        }
        if (!text.contains("#EXT-X-ENDLIST")) return 0L // 直播不预缓存
        val base = target.substringBeforeLast('/') + "/"
        val purified = runCatching { M3u8.purifyLocked(base, text).text }.getOrNull()
        if (!purified.isNullOrBlank() && purified.contains("#EXTM3U")) text = purified

        val dir = dirFor(context, episodeKey)
        dir.deleteRecursively()
        dir.mkdirs()
        val out = ArrayList<String>()
        var downloaded = 0L
        var segmentIndex = 0
        var budgetLeft = maxBytes
        for (raw in text.lines()) {
            val line = raw.trim()
            when {
                line.startsWith("#EXT-X-KEY") || line.startsWith("#EXT-X-MAP") -> {
                    out += rewriteUriTag(line, target, dir, headers, "asset_${segmentIndex++}")
                }
                line.isEmpty() || line.startsWith("#") -> out += raw
                else -> {
                    val segmentUrl = resolve(target, line)
                    if (budgetLeft > 0 && !cancelled.get()) {
                        val name = "seg_%05d.ts".format(segmentIndex)
                        val size = download(segmentUrl, headers, File(dir, name), budgetLeft)
                        if (size > 0) {
                            downloaded += size
                            budgetLeft -= size
                            out += name
                            onProgress(episodeKey, downloaded)
                        } else {
                            out += segmentUrl
                        }
                    } else {
                        out += segmentUrl
                    }
                    segmentIndex++
                }
            }
        }
        if (downloaded <= 0L) {
            dir.deleteRecursively()
            return 0L
        }
        File(dir, "playlist.m3u8").writeText(out.joinToString("\n"))
        return downloaded
    }

    /** KEY/MAP 的 URI 下载到本地并改写；失败保留远程绝对地址。 */
    private fun rewriteUriTag(
        line: String,
        base: String,
        dir: File,
        headers: Map<String, String>,
        name: String,
    ): String {
        val match = Regex("URI=\"([^\"]+)\"").find(line) ?: return line
        val remote = resolve(base, match.groupValues[1])
        val size = download(remote, headers, File(dir, name), Long.MAX_VALUE)
        val replacement = if (size > 0) name else remote
        return line.replace(match.value, "URI=\"$replacement\"")
    }

    private fun fetchText(url: String, headers: Map<String, String>): String? {
        val builder = Request.Builder().url(url)
        headers.forEach { (k, v) -> if (!k.equals("TVBox-Format", true)) builder.header(k, v) }
        client.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) return null
            val body = response.body()?.string() ?: return null
            return if (body.contains("#EXTM3U")) body else null
        }
    }

    private fun download(url: String, headers: Map<String, String>, dest: File, cap: Long): Long {
        return runCatching {
            val builder = Request.Builder().url(url)
            headers.forEach { (k, v) -> if (!k.equals("TVBox-Format", true)) builder.header(k, v) }
            client.newCall(builder.build()).execute().use { response ->
                if (!response.isSuccessful) return@use 0L
                val body = response.body() ?: return@use 0L
                var total = 0L
                dest.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    body.byteStream().use { input ->
                        while (true) {
                            if (cancelled.get()) break
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            total += read
                            if (total > cap) break
                        }
                    }
                }
                if (total == 0L || cancelled.get()) {
                    dest.delete()
                    0L
                } else total
            }
        }.getOrDefault(0L)
    }

    private fun pickVariant(master: String): String? {
        var best: String? = null
        var bestBandwidth = -1L
        var pendingBandwidth = 0L
        for (raw in master.lines()) {
            val line = raw.trim()
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                pendingBandwidth = Regex("BANDWIDTH=(\\d+)").find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            } else if (line.isNotEmpty() && !line.startsWith("#")) {
                if (pendingBandwidth >= bestBandwidth) {
                    bestBandwidth = pendingBandwidth
                    best = line
                }
                pendingBandwidth = 0L
            }
        }
        return best
    }

    private fun resolve(base: String, relative: String): String =
        runCatching { URI(base).resolve(relative).toString() }.getOrDefault(relative)
}
