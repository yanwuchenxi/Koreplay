package com.github.tvbox.osc.mobile.ext.adblock

import android.content.Context
import com.github.tvbox.osc.util.M3u8
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * m3u8 广告清洗流水线：
 * 拉取播放列表 → 第一阶段 core M3u8.purifyLocked（少数派域名/路径、CUE/DATERANGE
 * 广告标记、EXTINF 小数精度与帧率指纹、DISCONTINUITY 分组、主机正则规则）
 * → 第二阶段 M3u8Detox（异源短组常开零网络；中间插播 PTS 探针为深度清洗开关，
 * 默认关）→ 用户规则 → 30% 总阀（总删段超全片 30% 整轮回滚用原地址）
 * → 清洗结果写本地缓存文件，返回 file:// 地址给播放器。
 *
 * 结果缓存 120 秒（按地址+深度开关+用户规则）：命中零延迟、不重复探测；
 * 分析未完整跑完（预算中止）的结论不缓存。走中转 clean=1 的地址服务端已清洗，
 * 跳过深度探针避免重复探测。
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

    private class CacheEntry(val fileUrl: String?, val expireAtMs: Long)

    private val resultCache = ConcurrentHashMap<String, CacheEntry>()
    private const val CACHE_TTL_MS = 120_000L
    private const val OVERALL_SAFETY_RATIO = 0.30

    suspend fun clean(url: String, headers: Map<String, String>): String? = withContext(Dispatchers.IO) {
        if (!AdblockStore.enabled) return@withContext null
        val context = appContext ?: return@withContext null
        val deep = AdblockStore.deepClean && !isRelayCleaned(url)
        val cacheKey = url + "|" + deep + "|" + AdblockStore.userRules.hashCode()
        resultCache[cacheKey]?.let { entry ->
            if (System.currentTimeMillis() < entry.expireAtMs) {
                val cached = entry.fileUrl
                if (cached == null) return@withContext null
                if (File(cached.removePrefix("file://")).exists()) return@withContext cached
            }
            resultCache.remove(cacheKey)
        }
        val startedMs = System.currentTimeMillis()
        var completed = true
        val result = runCatching {
            var target = url
            var text = fetch(target, headers) ?: return@runCatching null
            // 主列表：选最高码率变体
            if (text.contains("#EXT-X-STREAM-INF")) {
                val variant = pickVariant(text) ?: return@runCatching null
                target = resolve(target, variant)
                text = fetch(target, headers) ?: return@runCatching null
            }
            if (!text.contains("#EXT-X-ENDLIST")) return@runCatching null // 直播不清洗
            val originalSegs = segmentCount(text)
            if (originalSegs <= 0) return@runCatching null
            val base = target.substringBeforeLast('/') + "/"
            val outcome = M3u8.purifyLocked(base, text)
            var cleaned = outcome.text ?: text
            val purifyRemoved = originalSegs - segmentCount(cleaned)
            // 第二阶段：异源短组 +（深度开关）PTS 探针；中转已清洗跳过探针
            val detox = M3u8Detox.detox(
                cleaned, target, headers,
                deep = deep && !isRelayCleaned(target),
                deadlineCapMs = startedMs + M3u8Detox.TOTAL_BUDGET_MS,
            )
            completed = detox.completed
            cleaned = detox.text
            val (ruled, ruleRemoved) = applyUserRules(cleaned)
            cleaned = ruled
            val removed = originalSegs - segmentCount(cleaned)
            if (removed <= 0 || cleaned == text) return@runCatching null
            // 30% 总阀：两阶段+用户规则总删段超限，整轮回滚用原地址
            if (removed > originalSegs * OVERALL_SAFETY_RATIO) {
                AdblockStore.recordAbort(hostOf(target), removed, originalSegs)
                return@runCatching null
            }
            val savedSec = (durationOf(text) - durationOf(cleaned)).coerceAtLeast(0.0)
            val dir = File(context.cacheDir, "adblock").apply { mkdirs() }
            val name = MessageDigest.getInstance("MD5")
                .digest(target.toByteArray()).joinToString("") { "%02x".format(it) } + ".m3u8"
            val file = File(dir, name)
            file.writeText(cleaned)
            val detail = buildList {
                if (purifyRemoved > 0) add("一阶段 $purifyRemoved")
                if (detox.foreignRemoved > 0) add("异源短组 ${detox.foreignRemoved}")
                if (detox.middleRemoved > 0) add("深度探针 ${detox.middleRemoved}")
                if (ruleRemoved > 0) add("规则 $ruleRemoved")
            }.joinToString(" · ")
            AdblockStore.record(hostOf(target), removed, savedSec, detail)
            "file://" + file.absolutePath
        }.getOrNull()
        if (completed) {
            if (resultCache.size > 64) resultCache.clear()
            resultCache[cacheKey] = CacheEntry(result, System.currentTimeMillis() + CACHE_TTL_MS)
        }
        result
    }

    /** 中转清洗地址（clean=1）：服务端已做两阶段，跳过深度探针。 */
    private fun isRelayCleaned(url: String): Boolean {
        val query = runCatching { URI(url).rawQuery }.getOrNull() ?: return false
        return query.split('&').any { it == "clean=1" }
    }

    private fun segmentCount(content: String): Int =
        content.lineSequence().count { val t = it.trim(); t.isNotEmpty() && !t.startsWith("#") }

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
