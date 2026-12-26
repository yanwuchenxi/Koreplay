package com.github.tvbox.osc.mobile.ui.player

import android.content.Context
import com.github.tvbox.osc.mobile.data.EpisodeNumber
import com.orhanobut.hawk.Hawk
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * 在线字幕：搜索 → 选一条 → 下载到缓存（GBK 转 UTF-8）→ 走现有外挂字幕链路挂载。
 * 源做成可插拔（[OnlineSubtitleSource]），当前只有迅雷免费接口；失效时换源不用动 UI 与挂载。
 * 接口为非官方公开接口，可能变更/限流：搜索结果内存缓存 10 分钟，失败只提示、不影响播放。
 */

/** 一条在线字幕结果。[durationMs] 是字幕对应的视频时长（迅雷字段 duration），0 = 未知。 */
data class OnlineSubtitleItem(
    val name: String,
    val simpleName: String,
    val ext: String,
    val languages: List<String>,
    val url: String,
    val durationMs: Long,
) {
    val label: String get() = simpleName.ifBlank { name }.ifBlank { "在线字幕" }

    val simplified: Boolean
        get() = languages.any { it.contains("简体") || it.contains("简中") } ||
            simpleName.startsWith("简体")

    /** 与当前视频时长的相对差；任一时长未知返回 null */
    fun durationDiffRatio(videoDurationMs: Long): Double? {
        if (videoDurationMs <= 0 || durationMs <= 0) return null
        return kotlin.math.abs(durationMs - videoDurationMs).toDouble() / videoDurationMs
    }

    fun durationMatched(videoDurationMs: Long): Boolean =
        (durationDiffRatio(videoDurationMs) ?: Double.MAX_VALUE) <= OnlineSubtitles.MATCH_RATIO
}

interface OnlineSubtitleSource {
    val id: Int
    val label: String
    suspend fun search(keyword: String): List<OnlineSubtitleItem>
}

object OnlineSubtitleSources {
    /** 预留多源（射手 / OpenSubtitles 等）：新源往这里加，设置页与面板自动跟随 */
    val all: List<OnlineSubtitleSource> = listOf(XunleiSubtitleSource)

    fun current(): OnlineSubtitleSource =
        all.firstOrNull { it.id == PlaybackPrefs.onlineSubtitleSource } ?: all.first()

    fun labelOf(id: Int): String = all.firstOrNull { it.id == id }?.label ?: all.first().label
}

/**
 * 迅雷字幕：GET https://api-shoulei-ssl.xunlei.com/oracle/subtitle?name=<片名>
 * 无鉴权；返回 {code:0,data:[{name,simple_name,ext,languages:[],url,duration(ms),...}]}，
 * 剧集按「片名 E集数」拼查询可搜分集（2026-12-25 实测）。
 */
private object XunleiSubtitleSource : OnlineSubtitleSource {
    override val id: Int = 0
    override val label: String = "迅雷"

    override suspend fun search(keyword: String): List<OnlineSubtitleItem> {
        val url = "https://api-shoulei-ssl.xunlei.com/oracle/subtitle?name=" +
            URLEncoder.encode(keyword, "UTF-8")
        val body = OnlineSubtitles.httpGetText(url)
        val json = JSONObject(body)
        val data = json.optJSONArray("data") ?: return emptyList()
        val items = ArrayList<OnlineSubtitleItem>(data.length())
        for (i in 0 until data.length()) {
            val obj = data.optJSONObject(i) ?: continue
            val downloadUrl = obj.optString("url").trim()
            if (downloadUrl.isEmpty()) continue
            val languages = ArrayList<String>()
            when (val raw = obj.opt("languages")) {
                is JSONArray -> for (j in 0 until raw.length()) {
                    raw.optString(j).trim().takeIf { it.isNotEmpty() }?.let { languages += it }
                }
                is String -> raw.split("&", "/", "、").map { it.trim() }
                    .filter { it.isNotEmpty() }.forEach { languages += it }
            }
            items += OnlineSubtitleItem(
                name = obj.optString("name").trim(),
                simpleName = obj.optString("simple_name").trim(),
                ext = obj.optString("ext").trim().lowercase().removePrefix("."),
                languages = languages,
                url = downloadUrl,
                durationMs = obj.optLong("duration", 0L),
            )
        }
        return items
    }
}

/**
 * 番号提取：从片名/详情标题里认出作品番号，归一化为大写连字符形式。
 * 认不准宁可返回 null（回退片名搜索），避免把年份/集数/分辨率当番号搜偏。
 */
internal object SubtitleCode {

    // FC2-PPV-1234567 / FC2PPV1234567 / FC2-1234567
    private val FC2 = Regex("""(?i)(?<![A-Z0-9])FC2(?:[-_ ]?PPV)?[-_ ]?(\d{5,8})(?![0-9])""")

    // 日期码：1pondo 010125_001、加勒比 010125-001 等 MMDDYY + 序号
    private val DATE_CODE = Regex("""(?<![0-9])(\d{6})[-_](\d{2,3})(?![0-9])""")

    // 数字前缀厂牌：300MAAN-123、259LUXU-1234、200GANA-3373
    private val DIGIT_PREFIX = Regex("""(?i)(?<![A-Z0-9])(\d{2,3}[A-Z]{2,6})[-_ ](\d{2,5})(?![0-9])""")

    // 标准番号：ABC-123、SSIS-001、HEYZO-1234、MIDA-637（可带 -C 中字后缀，剥掉）
    private val STANDARD = Regex("""(?i)(?<![A-Z0-9])([A-Z]{2,7})[-_ ](\d{2,5})(?:[-_ ]?C)?(?![0-9A-Z])""")

    // 无分隔：ABC123（字母≥3、数字 3~4 位才认，防误伤普通英文标题）
    private val NO_SEP = Regex("""(?i)(?<![A-Z0-9])([A-Z]{3,6})(\d{3,4})(?![0-9A-Z])""")

    // 纯数字码：括号内或独立成段的 6~8 位数字（FC2 纯数字等），年份长度不在内
    private val PURE_NUMERIC = Regex("""(?:^|[\[\(\s])(\d{6,8})(?=$|[\]\)\s])""")

    // 不是番号的字母前缀（集数/画质/格式等）
    private val EXCLUDED_PREFIX = setOf(
        "E", "EP", "S", "SE", "HD", "FHD", "UHD", "SD", "MP4", "MKV", "AVI",
        "MOV", "WEB", "DL", "VR", "CD", "DVD", "BD", "ISO", "TS", "FLV",
    )

    fun extract(title: String): String? {
        val text = title.trim()
        if (text.isEmpty()) return null
        FC2.find(text)?.let { return "FC2-PPV-${it.groupValues[1]}" }
        DATE_CODE.find(text)?.let {
            val date = it.groupValues[1]
            val month = date.substring(0, 2).toInt()
            val day = date.substring(2, 4).toInt()
            if (month in 1..12 && day in 1..31) return "${date}_${it.groupValues[2]}"
        }
        DIGIT_PREFIX.find(text)?.let {
            return "${it.groupValues[1].uppercase()}-${it.groupValues[2]}"
        }
        STANDARD.findAll(text).firstOrNull {
            it.groupValues[1].uppercase() !in EXCLUDED_PREFIX
        }?.let { return "${it.groupValues[1].uppercase()}-${it.groupValues[2]}" }
        NO_SEP.findAll(text).firstOrNull {
            it.groupValues[1].uppercase() !in EXCLUDED_PREFIX
        }?.let { return "${it.groupValues[1].uppercase()}-${it.groupValues[2]}" }
        PURE_NUMERIC.find(text)?.let { return it.groupValues[1] }
        return null
    }

    /**
     * 多路提取：按传入优先级逐个来源试（标题→详情字段→播放地址→封面→集名），
     * 第一个认出的为准。URL 来源先解码（%XX）再认，路径里的番号也算。
     */
    fun extractFrom(sources: List<String?>): String? {
        for (source in sources) {
            val text = source?.trim().orEmpty()
            if (text.isEmpty()) continue
            extract(text)?.let { return it }
            if (text.contains('%')) {
                val decoded = runCatching {
                    java.net.URLDecoder.decode(text, "UTF-8")
                }.getOrNull()
                if (!decoded.isNullOrBlank() && decoded != text) {
                    extract(decoded)?.let { return it }
                }
            }
        }
        return null
    }

    /** 字幕条目名是否含同一番号（归一化后比对，容忍无分隔/大小写写法） */
    fun matches(code: String, itemName: String): Boolean {
        val found = extract(itemName)
        if (found != null) return found == code
        val compact = itemName.uppercase().replace(Regex("[^A-Z0-9]"), "")
        return compact.contains(code.replace("-", "").replace("_", ""))
    }
}

internal object OnlineSubtitles {

    /** 时长差在此比例内算「时长匹配」 */
    const val MATCH_RATIO = 0.02

    private const val MAX_SUBTITLE_BYTES = 8 * 1024 * 1024
    private const val SEARCH_CACHE_MS = 10 * 60 * 1000L
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    private val client by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    // 搜索结果内存缓存：同一关键词短时间重复打开面板不重复打接口
    private val searchCache = HashMap<String, Pair<Long, List<OnlineSubtitleItem>>>()

    /** 从片名（认不出再看集名）提取番号 */
    fun codeOf(showName: String, episodeName: String = ""): String? =
        SubtitleCode.extract(showName) ?: SubtitleCode.extract(episodeName)

    /**
     * 默认关键词：认出番号就用番号（字幕站按番号索引最准）；
     * 认不出回退片名，剧集带 E集数（集号认不出就不带，免得搜偏）。
     */
    fun defaultKeyword(showName: String, episodeName: String, code: String? = null): String {
        (code ?: codeOf(showName, episodeName))?.let { return it }
        val show = showName.trim()
        if (show.isEmpty()) return ""
        val episode = EpisodeNumber.parse(episodeName) ?: return show
        return "$show E${episode.toString().padStart(2, '0')}"
    }

    /** 番号匹配优先，其次简体，其次时长差小者；时长未知排最后并保持接口原序 */
    fun sorted(
        items: List<OnlineSubtitleItem>,
        videoDurationMs: Long,
        code: String? = null,
    ): List<OnlineSubtitleItem> =
        items.sortedWith(
            compareByDescending<OnlineSubtitleItem> {
                code != null && SubtitleCode.matches(code, it.name + " " + it.simpleName)
            }.thenByDescending { it.simplified }
                .thenBy { it.durationDiffRatio(videoDurationMs) ?: Double.MAX_VALUE },
        )

    /**
     * 自动搜索的自动选择：第一条简体且（番号匹配或时长匹配）的；没有就不猜，返回 null。
     * 番号匹配时不强求时长（同番号不同压制时长差几秒是常态）。
     */
    fun bestAutoPick(
        items: List<OnlineSubtitleItem>,
        videoDurationMs: Long,
        code: String? = null,
    ): OnlineSubtitleItem? =
        sorted(items, videoDurationMs, code).firstOrNull {
            it.simplified && (it.durationMatched(videoDurationMs) ||
                (code != null && SubtitleCode.matches(code, it.name + " " + it.simpleName)))
        }

    suspend fun search(keyword: String): List<OnlineSubtitleItem> {
        val word = keyword.trim()
        if (word.isEmpty()) return emptyList()
        val source = OnlineSubtitleSources.current()
        val cacheKey = "${source.id}:$word"
        synchronized(searchCache) {
            val hit = searchCache[cacheKey]
            if (hit != null && System.currentTimeMillis() - hit.first < SEARCH_CACHE_MS) {
                return hit.second
            }
        }
        val results = source.search(word)
        synchronized(searchCache) { searchCache[cacheKey] = System.currentTimeMillis() to results }
        return results
    }

    /**
     * 下载到缓存目录并转成 UTF-8 存 .srt/.ass（迅雷字幕多为 GBK，不转码挂载必乱码）。
     * 同一下载地址复用同一缓存文件；转码失败回退原字节直存，交给字幕引擎的编码探测兜底。
     */
    suspend fun download(context: Context, item: OnlineSubtitleItem): File =
        withContext(Dispatchers.IO) {
            val ext = item.ext.takeIf { it in setOf("srt", "ass", "ssa", "vtt", "ttml") } ?: "srt"
            val dir = File(context.cacheDir, "online_subtitles").apply { mkdirs() }
            val file = File(dir, "${sha256(item.url)}.$ext")
            if (file.isFile && file.length() > 0) return@withContext file
            val bytes = httpGetBytes(item.url)
            if (bytes.isEmpty()) throw IOException("字幕文件为空")
            val text = runCatching { decodeSubtitle(bytes, item.languages) }.getOrNull()
            val tmp = File(dir, file.name + ".tmp")
            if (text != null) tmp.writeText(text, Charsets.UTF_8) else tmp.writeBytes(bytes)
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
            file
        }

    /**
     * 编码识别：BOM 优先，其次严格 UTF-8；失败按语言猜——纯繁体先试 Big5，其余 GB18030（GBK 超集）。
     * 严格解码都失败才用 GB18030 容错解码，保证总有文本可挂。
     */
    internal fun decodeSubtitle(bytes: ByteArray, languages: List<String> = emptyList()): String {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, Charsets.UTF_16LE).removePrefix("\uFEFF")
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, Charsets.UTF_16BE).removePrefix("\uFEFF")
        }
        decodeStrict(bytes, Charsets.UTF_8)?.let { return it }
        val traditionalOnly = languages.any { it.contains("繁体") || it.contains("繁中") } &&
            languages.none { it.contains("简体") || it.contains("简中") }
        if (traditionalOnly) {
            runCatching { Charset.forName("Big5") }.getOrNull()
                ?.let { decodeStrict(bytes, it) }?.let { return it }
        }
        val gb = runCatching { Charset.forName("GB18030") }.getOrNull()
            ?: runCatching { Charset.forName("GBK") }.getOrNull()
        if (gb != null) {
            decodeStrict(bytes, gb)?.let { return it }
            return String(bytes, gb)
        }
        return String(bytes, Charsets.UTF_8)
    }

    private fun decodeStrict(bytes: ByteArray, charset: Charset): String? = runCatching {
        charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    }.getOrNull()

    internal suspend fun httpGetText(url: String): String = withContext(Dispatchers.IO) {
        String(httpGetBytesBlocking(url, MAX_SUBTITLE_BYTES), Charsets.UTF_8)
    }

    private suspend fun httpGetBytes(url: String): ByteArray = withContext(Dispatchers.IO) {
        httpGetBytesBlocking(url, MAX_SUBTITLE_BYTES)
    }

    private fun httpGetBytesBlocking(url: String, maxBytes: Int): ByteArray {
        val request = okhttp3.Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Accept", "*/*")
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("请求失败 (HTTP ${response.code()})")
            val body = response.body() ?: throw IOException("响应为空")
            // 流式限长读：异常大响应不整包进内存
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            body.byteStream().use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (out.size() + read > maxBytes) throw IOException("响应过大")
                    out.write(buffer, 0, read)
                }
            }
            return out.toByteArray()
        }
    }

    internal fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}

/** 同片同集的字幕选择记忆：下次起播自动挂载（缓存文件被清则按原地址重下） */
internal object OnlineSubtitleStore {

    data class Remembered(
        val label: String,
        val filePath: String,
        val sourceUrl: String,
        val ext: String,
        val languages: List<String>,
    ) {
        fun asItem(): OnlineSubtitleItem = OnlineSubtitleItem(
            name = label,
            simpleName = label,
            ext = ext,
            languages = languages,
            url = sourceUrl,
            durationMs = 0L,
        )
    }

    /**
     * 记忆键：认出番号用番号（同番号换源/换标题写法也能命中同一记忆）；
     * 认不出用片名 + 集号（认不出集号用集名原文；电影只有片名）。
     */
    fun keyFor(showName: String, episodeName: String, code: String? = null): String {
        (code ?: OnlineSubtitles.codeOf(showName, episodeName))?.let { code ->
            return "mobile_online_sub_code_" + OnlineSubtitles.sha256(code).take(32)
        }
        val episode = EpisodeNumber.parse(episodeName)?.let { "E$it" }
            ?: episodeName.trim()
        return "mobile_online_sub_" + OnlineSubtitles.sha256(
            showName.trim() + "\u0000" + episode,
        ).take(32)
    }

    fun save(key: String, item: OnlineSubtitleItem, file: File) {
        val json = JSONObject()
            .put("label", item.label)
            .put("file", file.absolutePath)
            .put("url", item.url)
            .put("ext", item.ext)
            .put("languages", JSONArray(item.languages))
        Hawk.put(key, json.toString())
    }

    fun load(key: String): Remembered? {
        val raw = Hawk.get<String?>(key, null) ?: return null
        return runCatching {
            val json = JSONObject(raw)
            val languages = ArrayList<String>()
            json.optJSONArray("languages")?.let { array ->
                for (i in 0 until array.length()) {
                    array.optString(i).takeIf { it.isNotEmpty() }?.let { languages += it }
                }
            }
            Remembered(
                label = json.optString("label"),
                filePath = json.optString("file"),
                sourceUrl = json.optString("url"),
                ext = json.optString("ext"),
                languages = languages,
            ).takeIf { it.filePath.isNotEmpty() || it.sourceUrl.isNotEmpty() }
        }.getOrNull()
    }
}
