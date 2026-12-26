package com.github.tvbox.osc.mobile.ui.player

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 在线搜索字幕二级面板：关键词默认片名（剧集带 E集数）可编辑重搜；
 * 结果简体优先、时长差小优先，点选下载转码后挂载。失败/空态可重试，不影响播放。
 */
@Composable
internal fun OnlineSubtitleSheetContent(session: PlayerSession, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current

    var keyword by remember { mutableStateOf(session.onlineSubtitleKeyword()) }
    var searching by remember { mutableStateOf(false) }
    var searched by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var results by remember { mutableStateOf<List<OnlineSubtitleItem>>(emptyList()) }
    var downloadingUrl by remember { mutableStateOf<String?>(null) }
    var searchJob by remember { mutableStateOf<Job?>(null) }

    fun search() {
        val word = keyword.trim()
        if (word.isEmpty()) {
            error = "请输入片名再搜索"
            return
        }
        keyboard?.hide()
        searchJob?.cancel()
        searching = true
        error = null
        searchJob = scope.launch {
            try {
                results = OnlineSubtitles.search(word)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message?.takeIf { msg -> msg.isNotBlank() } ?: "搜索失败"
            }
            searching = false
            searched = true
        }
    }

    LaunchedEffect(Unit) { if (keyword.isNotBlank()) search() }

    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedTextField(
            value = keyword,
            onValueChange = { keyword = it },
            singleLine = true,
            placeholder = { Text("番号或片名，剧集可带 E01", fontSize = 13.sp) },
            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { search() }),
            textStyle = androidx.compose.ui.text.TextStyle(fontSize = 14.sp),
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(10.dp))
        Button(onClick = { search() }, enabled = !searching) {
            Text(if (searching) "搜索中" else "搜索", fontSize = 13.sp)
        }
    }
    Text(
        text = "字幕源：${OnlineSubtitleSources.current().label}" +
            (session.onlineSubtitleCode()?.let { " · 已识别番号 $it，番号匹配优先" }
                ?: " · 简体与时长匹配优先") + "，点选即下载挂载",
        fontSize = 11.sp,
        color = scheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 8.dp, top = 8.dp, bottom = 4.dp),
    )

    when {
        searching && results.isEmpty() -> Row(
            Modifier.fillMaxWidth().padding(vertical = 28.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(10.dp))
            Text("正在搜索字幕…", fontSize = 13.sp, color = scheme.onSurfaceVariant)
        }

        error != null && results.isEmpty() -> OnlineSubtitleEmpty(
            text = "搜索失败：$error",
            hint = "接口可能暂时不可用，不影响当前播放",
            onRetry = { search() },
        )

        searched && results.isEmpty() -> OnlineSubtitleEmpty(
            text = "没有找到字幕",
            hint = "换个关键词试试，剧集可去掉集数只搜片名",
            onRetry = { search() },
        )

        else -> {
            if (error != null) {
                Text(
                    text = "下载失败：$error，点任意一条可重试",
                    fontSize = 12.sp,
                    color = scheme.error,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                )
            }
            val sorted = OnlineSubtitles.sorted(results, session.duration, session.onlineSubtitleCode())
            sorted.take(50).forEachIndexed { index, item ->
                OnlineSubtitleRow(
                    item = item,
                    videoDurationMs = session.duration,
                    selected = session.onlineSubtitleName.isNotBlank() &&
                        session.externalSubtitleUrl.contains(OnlineSubtitles.sha256(item.url)),
                    downloading = downloadingUrl == item.url,
                    enabled = downloadingUrl == null,
                ) {
                    downloadingUrl = item.url
                    error = null
                    scope.launch {
                        try {
                            val file = OnlineSubtitles.download(context, item)
                            session.applyOnlineSubtitle(item, file)
                            Toast.makeText(context, "字幕已挂载", Toast.LENGTH_SHORT).show()
                            onDismiss()
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = e.message?.takeIf { msg -> msg.isNotBlank() } ?: "下载失败"
                        }
                        downloadingUrl = null
                    }
                }
                if (index != sorted.lastIndex.coerceAtMost(49)) PanelDivider()
            }
            if (sorted.size > 50) {
                Text(
                    text = "仅显示前 50 条，改关键词可缩小范围",
                    fontSize = 11.sp,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
                )
            }
        }
    }
}

@Composable
private fun OnlineSubtitleEmpty(text: String, hint: String, onRetry: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth().padding(vertical = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(text, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = scheme.onSurface)
        Spacer(Modifier.height(4.dp))
        Text(hint, fontSize = 12.sp, color = scheme.onSurfaceVariant)
        Spacer(Modifier.height(14.dp))
        OutlinedButton(onClick = onRetry) { Text("重试", fontSize = 13.sp) }
    }
}

@Composable
private fun OnlineSubtitleRow(
    item: OnlineSubtitleItem,
    videoDurationMs: Long,
    selected: Boolean,
    downloading: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = item.label,
                fontSize = 14.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = if (selected) scheme.primary else scheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (item.durationMatched(videoDurationMs)) {
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(scheme.primary.copy(alpha = 0.14f))
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                    ) {
                        Text("时长匹配", fontSize = 10.sp, color = scheme.primary, fontWeight = FontWeight.SemiBold)
                    }
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    text = onlineSubtitleDetail(item, videoDurationMs),
                    fontSize = 11.5.sp,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (downloading) {
            Spacer(Modifier.width(8.dp))
            CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
        } else if (selected) {
            Spacer(Modifier.width(8.dp))
            Icon(
                Icons.Rounded.Check,
                contentDescription = "已挂载",
                tint = scheme.primary,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/** 语言 · 格式 · 字幕时长（与当前视频的差） */
private fun onlineSubtitleDetail(item: OnlineSubtitleItem, videoDurationMs: Long): String {
    val parts = ArrayList<String>()
    if (item.languages.isNotEmpty()) parts += item.languages.joinToString("&")
    if (item.ext.isNotBlank()) parts += item.ext.uppercase()
    if (item.durationMs > 0) {
        val base = "时长 ${formatSubtitleDuration(item.durationMs)}"
        val diffSec = if (videoDurationMs > 0) {
            kotlin.math.abs(item.durationMs - videoDurationMs) / 1000
        } else {
            -1L
        }
        parts += when {
            diffSec < 0 -> base
            diffSec < 60 -> "$base（差 ${diffSec} 秒）"
            else -> "$base（差 ${diffSec / 60} 分 ${diffSec % 60} 秒）"
        }
    }
    return parts.joinToString(" · ")
}

private fun formatSubtitleDuration(ms: Long): String {
    val totalSec = ms / 1000
    val h = totalSec / 3600
    val m = totalSec % 3600 / 60
    val s = totalSec % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}
