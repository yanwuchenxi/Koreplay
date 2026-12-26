package com.github.tvbox.osc.mobile.ext.adblock

import android.content.Context
import com.github.tvbox.osc.util.M3u8
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * m3u8 广告清洗：拉取播放列表 → core 的 M3u8.purifyLocked 多重识别删广告段
 * （少数派域名/路径、CUE/DATERANGE 广告标记、EXTINF 小数精度与帧率指纹、DISCONTINUITY 分组）
 * → 再过用户规则 → 清洗结果写本地缓存文件，返回 file:// 地址给播放器。
 *
 * 只处理点播（#EXT-X-ENDLIST）媒体列表；主列表先选最高码率变体再清洗。
 * 没删到任何段、直播、拉取失败都返回 null，播放器继续用原地址，绝不阻断播放。
 */
object M3u8Cleaner {
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    @Volatile
    var appContext: Context? = null

    suspend fun clean(url: String, headers: Map<String, String>): String? = withContext(Dispatchers.IO) {
        if (!AdblockStore.enabled) return@withContext null
        val context = appContext ?: return@withContext null
        runCatching {
            var target = url
            var text = fetch(target, headers) ?: return@runCatching null
            // 主列表：选最高码率变体
            if (text.contains("#EXT-X-STREAM-INF")) {
                val variant = pickVariant(text) ?: return@runCatching null
                target = resolve(target, variant)
                text = fetch(target, headers) ?: return@runCatching null
            }
            if (!text.contains("#EXT-X-ENDLIST")) return@runCatching null // 直播不清洗
            val base = target.substringBeforeLast('/') + "/"
            val outcome = M3u8.purifyLocked(base, text)
            var cleaned = outcome.text ?: return@runCatching null
            var removed = outcome.adCount
            val (ruled, ruleRemoved) = applyUserRules(cleaned)
            cleaned = ruled
            removed += ruleRemoved
            if (removed <= 0 || cleaned == text) return@runCatching null
            val savedSec = (durationOf(text) - durationOf(cleaned)).coerceAtLeast(0.0)
            val dir = File(context.cacheDir, "adblock").apply { mkdirs() }
            val name = MessageDigest.getInstance("MD5")
                .digest(target.toByteArray()).joinToString("") { "%02x".format(it) } + ".m3u8"
            val file = File(dir, name)
            file.writeText(cleaned)
            AdblockStore.record(hostOf(target), removed, savedSec)
            "file://" + file.absolutePath
        }.getOrNull()
    }

    private fun fetch(url: String, headers: Map<String, String>): String? {
        val builder = Request.Builder().url(url)
        headers.forEach { (k, v) ->
            if (!k.equals("TVBox-Format", true)) builder.header(k, v)
        }
        client.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) return null
            val body = response.body()?.string() ?: return null
            return if (body.contains("#EXTM3U")) body else null
        }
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

    /** 用户规则过滤：命中分片连同其 EXTINF 等段标签一起删；删超一半视为误杀整单放弃。 */
    private fun applyUserRules(content: String): Pair<String, Int> {
        val rules = AdblockStore.userRules.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
        if (rules.isEmpty()) return content to 0
        val hostRules = rules.filter { it.startsWith("host:") }.map { it.removePrefix("host:").lowercase() }
        val regexRules = rules.filter { !it.startsWith("host:") }
            .mapNotNull { runCatching { Regex(it, RegexOption.IGNORE_CASE) }.getOrNull() }
        if (hostRules.isEmpty() && regexRules.isEmpty()) return content to 0

        val lines = content.lines()
        val totalSegments = lines.count { it.isNotBlank() && !it.startsWith("#") }
        val out = ArrayList<String>()
        var pendingTags = ArrayList<String>()
        var removed = 0
        for (line in lines) {
            val item = line.trim()
            when {
                item.isEmpty() -> if (pendingTags.isEmpty()) out += line else pendingTags += line
                item.startsWith("#EXTINF") || item.startsWith("#EXT-X-BYTERANGE") ||
                    item.startsWith("#EXT-X-PROGRAM-DATE-TIME") -> pendingTags += line
                item.startsWith("#") -> {
                    out += pendingTags; pendingTags = ArrayList(); out += line
                }
                else -> {
                    val host = hostOf(item)
                    val hit = hostRules.any { host.contains(it) } ||
                        regexRules.any { it.containsMatchIn(item) }
                    if (hit) {
                        pendingTags = ArrayList()
                        removed++
                    } else {
                        out += pendingTags; pendingTags = ArrayList(); out += line
                    }
                }
            }
        }
        out += pendingTags
        if (removed == 0 || removed > totalSegments / 2) return content to 0
        return out.joinToString("\n") to removed
    }

    private fun durationOf(content: String): Double =
        Regex("#EXTINF:([\\d.]+)").findAll(content).sumOf { it.groupValues[1].toDoubleOrNull() ?: 0.0 }

    private fun hostOf(url: String): String =
        runCatching { URI(url).host ?: url }.getOrDefault(url)

    private fun resolve(base: String, relative: String): String =
        runCatching { URI(base).resolve(relative).toString() }.getOrDefault(relative)
}
