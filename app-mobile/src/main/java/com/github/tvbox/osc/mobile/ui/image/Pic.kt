package com.github.tvbox.osc.mobile.ui.image

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.request.bitmapConfig
import coil3.request.crossfade
import coil3.size.Scale
import com.google.gson.JsonParser

/** 按域名补 Referer：豆瓣、腾讯、优酷这些图源都有防盗链 */
private fun autoReferer(url: String): String? {
    val lower = url.lowercase()
    return when {
        lower.contains("doubanio.com") || lower.contains("douban.com") -> "https://movie.douban.com/"
        lower.contains("qpic.cn") || lower.contains("v.qq.com") -> "https://v.qq.com/"
        lower.contains("ykimg.com") || lower.contains("youku.com") -> "https://www.youku.com/"
        lower.contains("iqiyipic.com") || lower.contains("iqiyi.com") -> "https://www.iqiyi.com/"
        lower.contains("mgtv.com") || lower.contains("hunantv.com") -> "https://www.mgtv.com/"
        lower.contains("sohucs.com") || lower.contains("sohu.com") -> "https://tv.sohu.com/"
        lower.contains("sinaimg.cn") || lower.contains("weibo.com") -> "https://weibo.com/"
        lower.contains("126.net") || lower.contains("163.com") -> "https://music.163.com/"
        lower.contains("hdslb.com") || lower.contains("bilibili.com") -> "https://www.bilibili.com/"
        lower.contains("tmdb.org") || lower.contains("themoviedb.org") -> "https://www.themoviedb.org/"
        else -> runCatching {
            val uri = Uri.parse(url)
            val host = uri.host
            if (host.isNullOrEmpty()) null else "${uri.scheme ?: "http"}://$host/"
        }.getOrNull()
    }
}

private val HEADER_SUFFIX = Regex("""@(Headers|Referer|User-Agent|Cookie)=""")
private val IMAGE_EXT = Regex("""\.(jpe?g|png|webp|avif|gif|bmp|svg)(\?.*)?$""", RegexOption.IGNORE_CASE)

/** 百分号编码空格/中文/非法字符，保留已有 %XX 与 [allow] 里的结构字符 */
private fun encodeChars(s: String, allow: String): String {
    val sb = StringBuilder(s.length)
    for (b in s.toByteArray(Charsets.UTF_8)) {
        val c = b.toInt() and 0xFF
        val ch = c.toChar()
        if (c in 0x21..0x7E && (ch.isLetterOrDigit() || ch in allow)) sb.append(ch)
        else sb.append('%').append("%02X".format(c))
    }
    return sb.toString()
}

/**
 * vod_pic 形态归一化（py/js/jar/node/db 与文件夹条目共用这一入口）：
 * //协议相对、https:/单斜杠、\/ 转义、proxy:// 本地代理、写死 9978 端口、
 * clan:// 本地路径、裸本地绝对/相对路径、裸 base64、中文/空格未编码地址。
 * 相对路径无站点基准可解析，按本地存储根目录下的图片文件处理。
 */
internal fun normalizePicUrl(raw: String, localPort: Int): String {
    var s = raw.trim().replace("\\/", "/")
    if (s.length >= 2 && s.first() == s.last() && (s.first() == '"' || s.first() == '\'')) {
        s = s.substring(1, s.length - 1).trim()
    }
    if (s.isEmpty() || s.equals("null", true) || s.equals("none", true)) return ""
    if (s.startsWith("data:", ignoreCase = true)) return s
    // 裸 base64 图片（按文件头识别）
    if (s.length > 100 && !s.contains("://") && s.none { it.isWhitespace() }) {
        val mime = when {
            s.startsWith("/9j/") -> "image/jpeg"
            s.startsWith("iVBOR") -> "image/png"
            s.startsWith("R0lG") -> "image/gif"
            s.startsWith("UklGR") -> "image/webp"
            else -> null
        }
        if (mime != null) return "data:$mime;base64,$s"
    }
    if (s.startsWith("//")) s = "https:$s"
    s = s.replace(Regex("""^(https?):/(?![/])""", RegexOption.IGNORE_CASE), "$1://")
    if (s.startsWith("proxy://", ignoreCase = true)) {
        s = "http://127.0.0.1:$localPort/proxy?" + s.substring("proxy://".length)
    }
    // 源写死 9978（js/jar 不走 PythonSpider 的替换）：换实际端口
    if (localPort != 9978) {
        s = s.replace("127.0.0.1:9978", "127.0.0.1:$localPort")
            .replace("localhost:9978", "localhost:$localPort")
    }
    val lower = s.lowercase()
    return when {
        lower.startsWith("http://") || lower.startsWith("https://") ->
            encodeChars(s, ":/?#[]@!$&'()*+,;=%~._-")
        lower.startsWith("clan://localhost/") ->
            "file://" + encodeChars("/storage/emulated/0/" + decodePath(s.substring("clan://localhost/".length)), "/~._-!$&'()*+,;=:")
        lower.startsWith("file://") ->
            "file://" + encodeChars(decodePath(s.substring("file://".length)), "/~._-!$&'()*+,;=:")
        s.startsWith("/") ->
            "file://" + encodeChars(decodePath(s), "/~._-!$&'()*+,;=:")
        // 相对图片路径（covers/x.jpg、./x.png）：按本地存储根解析
        IMAGE_EXT.containsMatchIn(s) && !s.contains("://") ->
            "file://" + encodeChars("/storage/emulated/0/" + decodePath(s.removePrefix("./")), "/~._-!$&'()*+,;=:")
        else -> s
    }
}

private fun decodePath(s: String): String =
    runCatching { java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") }.getOrDefault(s)

/** 解析 TVBox 图片地址，规则同 core 的 ImgUtil.getUrl，并做形态归一化 */
private fun parse(raw: String): Pair<String, NetworkHeaders?> {
    val trimmed = raw.trim()
    if (trimmed.startsWith("data:", ignoreCase = true)) return trimmed to null
    // 只在已知 headers 后缀处切分，地址本身含 @（路径/用户信息）不误切
    val suffixAt = HEADER_SUFFIX.find(trimmed)?.range?.first ?: trimmed.length
    val url = normalizePicUrl(
        trimmed.substring(0, suffixAt),
        runCatching { com.github.catvod.Proxy.getPort() }.getOrDefault(9978),
    )
    if (url.isEmpty()) return "" to null
    val raw = trimmed

    val builder = NetworkHeaders.Builder()
    var hasHeader = false
    var hasReferer = false

    raw.substringAfter("@Headers=", "")
        .takeIf { it.isNotEmpty() }
        ?.substringBefore('@')
        ?.let { encoded ->
            runCatching { JsonParser.parseString(Uri.decode(encoded)).asJsonObject }
                .getOrNull()
                ?.entrySet()
                ?.forEach { (k, v) ->
                    builder.set(k, v.asString)
                    hasHeader = true
                    if (k.equals("Referer", ignoreCase = true)) hasReferer = true
                }
        }

    fun valueOf(key: String): String? =
        raw.substringAfter("@$key=", "").takeIf { it.isNotEmpty() }?.substringBefore('@')

    valueOf("Cookie")?.let { builder.set("Cookie", it); hasHeader = true }
    valueOf("User-Agent")?.let { builder.set("User-Agent", it); hasHeader = true }
    valueOf("Referer")?.let { builder.set("Referer", it); hasHeader = true; hasReferer = true }

    // 地址没带 Referer 时按域名补一个，防盗链的图才拉得到（本地文件不补）
    if (!hasReferer && url.startsWith("http")) {
        autoReferer(url)?.let { builder.set("Referer", it); hasHeader = true }
    }

    return url to if (hasHeader) builder.build() else null
}

/** 旧签名保持不动：已发布的插件按这个 ABI 调用，签名一变它们就得重发 */
@Composable
fun rememberPicModel(raw: String?, sizePx: Int? = null): ImageRequest? =
    rememberPicModelFade(raw, sizePx, 180)

/** 主题预览要自己定渐变时长 */
@Composable
fun rememberPicModelFade(raw: String?, sizePx: Int? = null, crossfadeMs: Int = 180): ImageRequest? {
    val context = LocalContext.current
    return remember(raw, sizePx, crossfadeMs, context) {
        if (raw.isNullOrBlank()) return@remember null
        val (url, headers) = parse(raw)
        if (url.isEmpty()) null
        else ImageRequest.Builder(context)
            .data(url)
            .apply { headers?.let { httpHeaders(it) } }
            // sizePx 用于动图 logo：容器虽小，但按较大分辨率解码，避免动图被压成单帧
            .apply { sizePx?.let { size(it) } }
            .crossfade(crossfadeMs)
            .build()
    }
}

/** 缩略取样请求：压到 [sidePx] 边长、等比缩放、关硬件位图，要读像素算背景亮度 */
fun picSampleRequest(context: Context, raw: String?, sidePx: Int): ImageRequest? {
    if (raw.isNullOrBlank()) return null
    val (url, headers) = parse(raw)
    if (url.isEmpty()) return null
    return ImageRequest.Builder(context)
        .data(url)
        .apply { headers?.let { httpHeaders(it) } }
        .size(sidePx)
        .scale(Scale.FIT)
        .allowHardware(false)
        .bitmapConfig(Bitmap.Config.ARGB_8888)
        .build()
}
