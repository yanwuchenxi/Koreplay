package com.github.tvbox.osc.mobile.ext.adblock

import java.net.URI
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 第二阶段广告清洗（移植自 TVBox 手机版 M3u8Detox.java，判据/阈值照原值；
 * 对照实现为 Altare 中转 detox.py）：
 *
 * 1. 异源短组（零网络，常开）：非主组目录与主组不相交 + 时长≤45s + 段数≤20
 *    → 整组删；保险丝计入删减 ≤ max(全片 10%, 60s)、全部删减 ≤40%，
 *    超限整条回滚；重复组时长豁免计入；主组 <90s 不启用。
 * 2. 中间插播 PTS 探针（深度清洗，开关控制）：按 DISCONTINUITY 分组 →
 *    并行探每组首段码率，高码率组为候选簇（无候选走全边界扫）→
 *    探组边界 PTS 跳变 → 被双缝夹住、≤45s/≤20 段、含高码率段的组群整簇删；
 *    全扫模式解释不掉的强缝 >组数/3 整扫回滚。
 *
 * 保守原则：拿不准绝不删；任何失败/超时回退入参文本，绝不阻断播放。
 * 加密分片（EXT-X-KEY）/fMP4（EXT-X-MAP）不是 TS，跳过探针（异源短组仍跑）。
 */
object M3u8Detox {
    // 对应 M3u8Detox.java 静态常量，原值
    private const val SPLICE_DELTA = 0.5
    private const val STRONG_SPLICE_DELTA = 2.0
    private const val SWEEP_EXTRA_MS = 3_500L
    private const val RUN_MAX_SEC = 45.0
    private const val RUN_MAX_SEGS = 20
    private const val RATE_RATIO = 1.5
    private const val FOREIGN_FUSE_RATIO = 0.10
    private const val FOREIGN_FUSE_ABS_SEC = 60.0
    private const val FOREIGN_FUSE_MAX_RATIO = 0.40
    private const val RATE_ABS = 1600.0
    private const val PREFIX = 131_072
    private const val SUFFIX = 262_144
    private const val MAX_GROUPS = 96
    private const val THREADS = 16
    const val TOTAL_BUDGET_MS = 8_000L
    private const val RANGE_200_WHOLE_MAX = 32L * 1024 * 1024
    private const val DEFAULT_UA = "okhttp/3.12.0"

    /** 中间插播分析全局串行（正播与预加载不抢带宽），等锁受整轮截止约束。 */
    private val analyzeLock = ReentrantLock()

    class Result(
        val text: String,
        val foreignRemoved: Int,
        val middleRemoved: Int,
        /** 分析完整跑完（预算中止/等锁超时为 false，结论不缓存）。 */
        val completed: Boolean,
    ) {
        val removed: Int get() = foreignRemoved + middleRemoved
    }

    private class Seg(val dur: Double, val urlRaw: String, val extinfIdx: Int, val urlIdx: Int)

    private class Group {
        val items = ArrayList<Seg>()
    }

    private class Info(val firstUrl: String, val lastUrl: String, val firstDur: Double) {
        @Volatile var kbps: Double = -1.0
    }

    /**
     * @param deep 是否跑 PTS 深度探针（异源短组不受此开关影响）
     * @param deadlineCapMs 整轮绝对截止（System.currentTimeMillis 口径）
     */
    @JvmOverloads
    fun detox(
        text: String,
        sourceUrl: String,
        headers: Map<String, String>,
        deep: Boolean,
        deadlineCapMs: Long,
        probeClient: OkHttpClient? = null,
    ): Result {
        return runCatching { detoxInner(text, sourceUrl, headers, deep, deadlineCapMs, probeClient) }
            .getOrElse { Result(text, 0, 0, completed = false) }
    }

    private fun detoxInner(
        text: String,
        sourceUrl: String,
        headers: Map<String, String>,
        deep: Boolean,
        deadlineCapMs: Long,
        probeClient: OkHttpClient?,
    ): Result {
        val (lines, groups) = buildGroups(text)
        val n = groups.size
        var mainIdx = -1
        var mainDur = -1.0
        for (i in groups.indices) {
            val d = groupDur(groups[i])
            if (d > mainDur) {
                mainDur = d
                mainIdx = i
            }
        }
        val drop = BooleanArray(n)
        var foreignRemoved = 0
        var middleRemoved = 0
        var completed = true

        // ---- 异源短组（零网络）----
        if (n >= 2 && mainIdx >= 0 && mainDur >= 90) {
            val totalDur = groups.sumOf { groupDur(it) }
            val mainDirs = dirSet(groups[mainIdx], sourceUrl)
            val cand = ArrayList<Int>()
            var candSegs = 0
            var candSec = 0.0
            for (k in 0 until n) {
                if (k == mainIdx) continue
                val g = groups[k]
                val d = groupDur(g)
                if (d > 0 && d <= RUN_MAX_SEC && g.items.size <= RUN_MAX_SEGS &&
                    dirSet(g, sourceUrl).intersect(mainDirs).isEmpty()
                ) {
                    cand += k
                    candSegs += g.items.size
                    candSec += d
                }
            }
            if (cand.isNotEmpty() && totalDur > 0) {
                val sigCount = HashMap<String, Int>()
                val sigOf = HashMap<Int, String>()
                for (k in cand) {
                    val sig = groups[k].items.joinToString("") { it.urlRaw + "\n" }
                    sigOf[k] = sig
                    sigCount[sig] = (sigCount[sig] ?: 0) + 1
                }
                val dupSec = cand.filter { (sigCount[sigOf[it]] ?: 0) >= 2 }
                    .sumOf { groupDur(groups[it]) }
                val countedSec = candSec - dupSec
                val fuseLimit = max(totalDur * FOREIGN_FUSE_RATIO, FOREIGN_FUSE_ABS_SEC)
                val hardCap = totalDur * FOREIGN_FUSE_MAX_RATIO
                if (countedSec <= fuseLimit && candSec <= hardCap) {
                    for (k in cand) drop[k] = true
                    foreignRemoved = candSegs
                }
                // 超限整条回滚：不删任何异源组
            }
        }

        // ---- 中间插播 PTS 探针（深度清洗）----
        val encrypted = text.contains("#EXT-X-KEY") || text.contains("#EXT-X-MAP")
        if (deep && !encrypted && n in 3..MAX_GROUPS && mainDur >= 45) {
            val waitMs = max(0L, deadlineCapMs - System.currentTimeMillis())
            val locked = runCatching {
                analyzeLock.tryLock(waitMs, TimeUnit.MILLISECONDS)
            }.getOrDefault(false)
            if (locked) {
                try {
                    val dl = min(System.currentTimeMillis() + budgetMs(n), deadlineCapMs)
                    val prober = Prober(headers, deadlineCapMs, probeClient)
                    val mid = detoxMiddle(prober, sourceUrl, groups, mainIdx, dl, deadlineCapMs)
                    for (k in 0 until n) if (mid.drop[k]) drop[k] = true
                    middleRemoved = mid.removedSegs
                    completed = mid.completed
                } finally {
                    analyzeLock.unlock()
                }
            } else {
                completed = false
            }
        }

        if (foreignRemoved + middleRemoved == 0) {
            return Result(text, 0, 0, completed)
        }
        // 重建清单：删命中组的 EXTINF+分片行，其余分片/URI 属性绝对化
        val cut = HashSet<Int>()
        var dedup = 0
        for (k in 0 until n) {
            if (!drop[k]) continue
            dedup += groups[k].items.size
            for (s in groups[k].items) {
                if (s.extinfIdx >= 0) cut += s.extinfIdx
                cut += s.urlIdx
            }
        }
        val uriAttr = Regex("""URI="([^"]*)"""")
        val out = ArrayList<String>(lines.size)
        for ((idx, raw) in lines.withIndex()) {
            if (idx in cut) continue
            val t = raw.trim()
            when {
                t.isEmpty() -> out += raw
                !t.startsWith("#") -> out += toAbsolute(sourceUrl, t)
                else -> out += uriAttr.replace(t) { m ->
                    val u = m.groupValues[1]
                    if (u.isNotEmpty() && !u.startsWith("http://") && !u.startsWith("https://")) {
                        "URI=\"" + toAbsolute(sourceUrl, u) + "\""
                    } else {
                        m.value
                    }
                }
            }
        }
        // foreign/middle 计数可能重叠同一组，按 dedup 修正总数口径：
        // 保持 foreign 不变，middle 取差值（下限 0）
        val midAdj = max(0, dedup - foreignRemoved)
        return Result(out.joinToString("\n"), foreignRemoved, midAdj, completed)
    }

    private fun budgetMs(groups: Int): Long =
        min(6_500L, max(5_000L, 3_500L + groups * 45L))

    private fun buildGroups(text: String): Pair<List<String>, List<Group>> {
        val lines = text.replace("\r", "").split("\n")
        val groups = ArrayList<Group>()
        var g: Group? = null
        var pendingIdx = -1
        for ((idx, raw) in lines.withIndex()) {
            val t = raw.trim()
            if (t.startsWith("#EXT-X-DISCONTINUITY")) {
                if (g != null && g.items.isNotEmpty()) groups += g
                g = Group()
                continue
            }
            if (g == null) g = Group()
            when {
                t.startsWith("#EXTINF") -> pendingIdx = idx
                t.isNotEmpty() && !t.startsWith("#") -> {
                    val dur = if (pendingIdx >= 0) parseExtinfDur(lines[pendingIdx]) else Double.NaN
                    g.items += Seg(dur, t, pendingIdx, idx)
                    pendingIdx = -1
                }
            }
        }
        if (g != null && g.items.isNotEmpty()) groups += g
        return lines to groups
    }

    private fun parseExtinfDur(line: String): Double {
        val colon = line.indexOf(':')
        var s = if (colon >= 0) line.substring(colon + 1) else line
        val comma = s.indexOf(',')
        if (comma >= 0) s = s.substring(0, comma)
        return s.trim().toDoubleOrNull() ?: Double.NaN
    }

    private fun groupDur(g: Group): Double =
        g.items.sumOf { if (it.dur.isNaN()) 0.0 else it.dur }

    private fun dirSet(g: Group, sourceUrl: String): Set<String> {
        val out = HashSet<String>()
        for (s in g.items) {
            val absUrl = toAbsolute(sourceUrl, s.urlRaw)
            val li = absUrl.lastIndexOf('/')
            out += if (li >= 0) absUrl.substring(0, li) else absUrl
        }
        return out
    }

    private fun toAbsolute(base: String, line: String): String {
        val t = line.trim()
        if (t.isEmpty() || t.startsWith("http://") || t.startsWith("https://")) return t
        return runCatching { URI(base).resolve(t).toString() }.getOrDefault(t)
    }

    // ---- 中间插播 ----

    private class MiddleResult(
        val drop: BooleanArray,
        val removedSegs: Int,
        val completed: Boolean,
    )

    private fun detoxMiddle(
        prober: Prober,
        sourceUrl: String,
        groups: List<Group>,
        mainIdx: Int,
        deadlineMsIn: Long,
        deadlineCap: Long,
    ): MiddleResult {
        var deadlineMs = deadlineMsIn
        val n = groups.size
        val drop = BooleanArray(n)
        val infos: List<Info?> = groups.map { g ->
            val first = g.items.first()
            val last = g.items.last()
            if (!first.dur.isNaN() && first.dur > 0) {
                Info(toAbsolute(sourceUrl, first.urlRaw), toAbsolute(sourceUrl, last.urlRaw), first.dur)
            } else {
                null
            }
        }
        val pool = Executors.newFixedThreadPool(THREADS) { r ->
            Thread(r, "adblock-detox").apply { isDaemon = true }
        }
        try {
            // 1) 并行探码率（每组首段）
            val rateFutures = ArrayList<Future<*>>()
            for (info in infos) {
                if (info == null) continue
                rateFutures += pool.submit(Callable {
                    val length = prober.httpLen(info.firstUrl)
                    if (length > 0) info.kbps = length * 8.0 / 1000.0 / info.firstDur
                })
            }
            for (f in rateFutures) {
                val remain = deadlineMs - System.currentTimeMillis()
                if (remain <= 0) break
                try { f.get(remain, TimeUnit.MILLISECONDS) } catch (_: Exception) { break }
            }
            if (System.currentTimeMillis() > deadlineMs) {
                return MiddleResult(drop, 0, completed = false)
            }
            val rates = infos.filterNotNull().map { it.kbps }.filter { it > 0 }.sorted()
            if (rates.size < 4) return MiddleResult(drop, 0, completed = true)
            val median = rates[rates.size / 2]
            val mainRate = if (mainIdx in 0 until n) infos[mainIdx]?.kbps ?: -1.0 else -1.0
            val anchor = if (mainRate > 0) mainRate else median
            val threshold = max(anchor * RATE_RATIO, RATE_ABS)

            fun isCand(i: Int): Boolean {
                val inf = infos[i] ?: return false
                return inf.kbps >= threshold && i != mainIdx
            }

            // 2) 高码率候选簇 → 圈定要探的组边界；无候选 → 全边界扫
            val clusters = ArrayList<Pair<Int, Int>>()
            var ci = 0
            while (ci < n) {
                if (!isCand(ci)) {
                    ci++
                    continue
                }
                var cj = ci
                while (cj + 1 < n && isCand(cj + 1)) cj++
                clusters += ci to cj
                ci = cj + 1
            }
            val sweep = clusters.isEmpty()
            if (sweep) deadlineMs = min(deadlineMs + SWEEP_EXTRA_MS, deadlineCap)
            val bndSet = sortedSetOf<Int>()
            if (sweep) {
                for (k in 1 until n) {
                    if (infos[k - 1] != null && infos[k] != null) bndSet += k
                }
            } else {
                for ((c0, c1) in clusters) {
                    for (k in c0..c1 + 1) {
                        if (k in 1 until n && infos[k - 1] != null && infos[k] != null) bndSet += k
                    }
                }
            }
            val splice = BooleanArray(n)
            var partial = false
            val bndList = bndSet.toList()
            val bndFutures = bndList.map { k ->
                pool.submit(Callable { probeBoundary(prober, infos[k - 1]!!, infos[k]!!) })
            }
            for ((bi, k) in bndList.withIndex()) {
                val remain = deadlineMs - System.currentTimeMillis()
                if (remain <= 0) {
                    partial = true
                    break
                }
                val d = runCatching { bndFutures[bi].get(remain, TimeUnit.MILLISECONDS) }
                    .getOrNull()
                if (d != null) {
                    splice[k] = abs(d) > if (sweep) STRONG_SPLICE_DELTA else SPLICE_DELTA
                }
            }

            // 3) 双缝夹住的组群：时长/段数达标且含高码率段（扫模式免码率）→ 整簇删
            val explained = BooleanArray(n)
            var removedSegs = 0
            var a = 1
            while (a < n) {
                if (!splice[a] || a == mainIdx) {
                    a++
                    continue
                }
                var b = a + 1
                while (b < n && !splice[b]) b++
                if (b >= n) break
                var runSec = 0.0
                var runSegs = 0
                var hitMain = false
                var rateHit = -1.0
                for (k in a until b) {
                    if (k == mainIdx) {
                        hitMain = true
                        break
                    }
                    runSec += groupDur(groups[k])
                    runSegs += groups[k].items.size
                    val kbps = infos[k]?.kbps ?: -1.0
                    if (kbps > rateHit) rateHit = kbps
                }
                if (!hitMain && runSec > 0 && runSec <= RUN_MAX_SEC &&
                    runSegs <= RUN_MAX_SEGS && (sweep || rateHit >= threshold)
                ) {
                    for (k in a until b) {
                        drop[k] = true
                        removedSegs += groups[k].items.size
                    }
                    explained[a] = true
                    explained[b] = true
                }
                a = b
            }
            if (sweep) {
                // 野生 PTS 后置判定：解释不掉的强缝 > 组数/3 → 整扫回滚放弃
                var unexplained = 0
                for (k in 1 until n) if (splice[k] && !explained[k]) unexplained++
                if (unexplained > n / 3) {
                    return MiddleResult(BooleanArray(n), 0, completed = !partial)
                }
            }
            return MiddleResult(drop, removedSegs, completed = !partial)
        } finally {
            pool.shutdown()
        }
    }

    private fun probeBoundary(prober: Prober, prev: Info, nxt: Info): Double? {
        return runCatching {
            val tail = prober.fetchTail(prev.lastUrl) ?: return null
            val lp = scanVideoPts(tail, wantFirst = false) ?: return null
            val head = prober.httpGetBytes(nxt.firstUrl, "bytes=0-${PREFIX - 1}") ?: return null
            val fp = scanVideoPts(head, wantFirst = true) ?: return null
            normalizePtsDelta(fp - lp)
        }.getOrNull()
    }

    // ---- HTTP 探测 ----

    private class Prober(
        headers: Map<String, String>,
        private val deadlineCapMs: Long,
        baseClient: OkHttpClient?,
    ) {
        private val headers: Map<String, String> = run {
            val h = LinkedHashMap<String, String>()
            for ((k, v) in headers) {
                if (!k.equals("TVBox-Format", true)) h[k] = v
            }
            if (h.keys.none { it.equals("User-Agent", true) }) h["User-Agent"] = DEFAULT_UA
            h
        }
        private val client: OkHttpClient = run {
            val remain = deadlineCapMs - System.currentTimeMillis()
            val callTimeout = max(1_000L, min(10_000L, remain))
            (baseClient?.newBuilder() ?: OkHttpClient.Builder())
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .callTimeout(callTimeout, TimeUnit.MILLISECONDS)
                .build()
        }

        private fun request(url: String, range: String? = null): Request {
            val builder = Request.Builder().url(url)
            for ((k, v) in headers) builder.header(k, v)
            if (range != null) builder.header("Range", range)
            return builder.build()
        }

        /** 总长：HEAD Content-Length → Range bytes=0-0 的 Content-Range 总量。 */
        fun httpLen(url: String): Long {
            if (System.currentTimeMillis() > deadlineCapMs) return -1
            runCatching {
                val req = request(url).newBuilder().head().build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val length = resp.header("Content-Length")?.trim()?.toLongOrNull() ?: -1
                        if (length > 0) return length
                    }
                }
            }
            if (System.currentTimeMillis() > deadlineCapMs) return -1
            runCatching {
                client.newCall(request(url, "bytes=0-0")).execute().use { resp ->
                    if (resp.code() == 206) {
                        val cr = resp.header("Content-Range") ?: ""
                        val total = cr.substringAfterLast('/').trim().toLongOrNull() ?: -1
                        if (total > 0) return total
                    }
                }
            }
            return -1
        }

        fun httpGetBytes(url: String, range: String?): ByteArray? {
            if (System.currentTimeMillis() > deadlineCapMs) return null
            return runCatching {
                client.newCall(request(url, range)).execute().use { resp ->
                    val code = resp.code()
                    if (code != 200 && code != 206) return null
                    val body = resp.body() ?: return null
                    if (range != null && code == 200) {
                        // 服务器无视 Range 回整段：头窗只读前 N 字节；
                        // 尾窗整段超 32MB 上限判探测失败
                        val headEnd = parseHeadRangeEnd(range)
                        if (headEnd > 0) {
                            return readAtMost(body.byteStream(), (headEnd + 1).toInt())
                        }
                        val length = resp.header("Content-Length")?.trim()?.toLongOrNull() ?: -1
                        if (length < 0 || length > RANGE_200_WHOLE_MAX) return null
                    }
                    body.bytes()
                }
            }.getOrNull()
        }

        /** 末段尾窗：优先显式 start-end，其次整段，最后后缀 Range。 */
        fun fetchTail(url: String): ByteArray? {
            val length = httpLen(url)
            if (length > 0) {
                if (length > SUFFIX * 2) {
                    val b = httpGetBytes(url, "bytes=${length - SUFFIX}-${length - 1}")
                    if (b != null && b.size > 1000) return b
                } else if (length < 26_214_400) {
                    val b = httpGetBytes(url, null)
                    if (b != null && b.size > 1000) return b
                }
            }
            val b = httpGetBytes(url, "bytes=-$SUFFIX")
            return if (b != null && b.size > 1000) b else null
        }

        private fun parseHeadRangeEnd(range: String): Long {
            if (!range.startsWith("bytes=0-")) return -1
            return range.removePrefix("bytes=0-").trim().toLongOrNull() ?: -1
        }

        private fun readAtMost(stream: java.io.InputStream, maxBytes: Int): ByteArray {
            val out = java.io.ByteArrayOutputStream(min(maxBytes, 8192))
            val buf = ByteArray(8192)
            while (out.size() < maxBytes) {
                val read = stream.read(buf, 0, min(buf.size, maxBytes - out.size()))
                if (read <= 0) break
                out.write(buf, 0, read)
            }
            return out.toByteArray()
        }
    }

    // ---- TS / PTS 解析 ----

    private fun readPts(buf: ByteArray, p: Int): Double {
        fun u(i: Int) = buf[i].toInt() and 0xFF
        val v = (((u(p) shr 1) and 7).toLong() shl 30) or
            (u(p + 1).toLong() shl 22) or
            (((u(p + 2) shr 1) and 0x7F).toLong() shl 15) or
            (u(p + 3).toLong() shl 7) or
            ((u(p + 4) shr 1) and 0x7F).toLong()
        return v / 90000.0
    }

    private fun normalizePtsDelta(deltaSec: Double): Double {
        val ring = 8589934592.0 / 90000.0 // 2^33 ticks @90kHz
        var wrapped = deltaSec % ring
        if (wrapped > ring / 2.0) wrapped -= ring
        else if (wrapped < -ring / 2.0) wrapped += ring
        return wrapped
    }

    /** 在 TS 缓冲内解析视频主 PID 的 PTS；wantFirst 取最早，否则取最晚。 */
    fun scanVideoPts(buf: ByteArray?, wantFirst: Boolean): Double? {
        if (buf == null || buf.size < 188) return null
        fun u(i: Int) = buf[i].toInt() and 0xFF
        val rawN = buf.size - (buf.size % 188)
        var start = -1
        var s = 0
        while (s + 188 < rawN) {
            if (u(s) == 0x47 && u(s + 188) == 0x47 &&
                (s + 376 >= rawN || u(s + 376) == 0x47)
            ) {
                start = s
                break
            }
            s++
        }
        if (start < 0) return null
        val n = rawN - ((rawN - start) % 188)
        var pmtPid = -1
        // pid -> [min, max, isVideo(1/0), count]
        val pes = HashMap<Int, DoubleArray>()
        var o = start
        while (o < n) {
            val pkt = o
            o += 188
            if (u(pkt) != 0x47) continue
            val pusi = (u(pkt + 1) and 0x40) != 0
            val afc = (u(pkt + 3) shr 4) and 3
            val pid = ((u(pkt + 1) and 0x1F) shl 8) or u(pkt + 2)
            var p = pkt + 4
            if (afc == 3) p += 1 + u(pkt + 4)
            if (afc == 2 || afc == 0 || p + 9 > pkt + 188) continue
            if (pid == 0 && pusi && pmtPid < 0) {
                p += u(p) + 1
                if (p + 12 > pkt + 188) continue
                val seclen = ((u(p + 1) and 0x0F) shl 8) or u(p + 2)
                var q = p + 8
                val end = p + 3 + seclen - 4
                while (q + 4 <= end && q < buf.size) {
                    val prog = (u(q) shl 8) or u(q + 1)
                    if (prog != 0) {
                        pmtPid = ((u(q + 2) and 0x1F) shl 8) or u(q + 3)
                        break
                    }
                    q += 4
                }
                continue
            }
            if (!pusi || pid == 0 || pid == pmtPid || pid == 0x1FFF) continue
            val sid = u(p + 3)
            val video = sid in 0xE0..0xEF
            val audio = sid in 0xC0..0xDF
            if (!video && !audio) continue
            val flags = u(p + 7)
            if ((flags and 0x80) == 0) continue
            val phLen = u(p + 8)
            if (phLen < 5 || p + 9 + phLen > pkt + 188) continue
            val t = (u(p + 9) shr 4) and 3
            if (t != 2 && t != 3) continue
            val v = readPts(buf, p + 9)
            val acc = pes[pid]
            if (acc == null) {
                pes[pid] = doubleArrayOf(v, v, if (video) 1.0 else 0.0, 1.0)
            } else {
                acc[0] = min(acc[0], v)
                acc[1] = max(acc[1], v)
                acc[3] += 1
            }
        }
        var best: DoubleArray? = null
        var bestCount = -1.0
        for (acc in pes.values) {
            if (acc[2] == 0.0) continue
            if (acc[3] > bestCount) {
                bestCount = acc[3]
                best = acc
            }
        }
        val b = best ?: return null
        return if (wantFirst) b[0] else b[1]
    }
}
