package com.github.tvbox.osc.mobile.ext.adblock

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun AdblockScreen(onBack: () -> Unit) {
    var enabled by remember { mutableStateOf(AdblockStore.enabled) }
    var rules by remember { mutableStateOf(AdblockStore.userRules) }
    var refresh by remember { mutableStateOf(0) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("视频去广告", fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            TextButton(onClick = onBack) { Text("返回") }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            "播放 m3u8 时自动清洗广告分片：少数派域名、CUE 广告标记、切片时长指纹多重识别，" +
                "删超一半自动放弃清洗用原地址。直播与 mp4 直链不处理。",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(16.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("启用去广告", modifier = Modifier.weight(1f), fontSize = 16.sp)
            Switch(checked = enabled, onCheckedChange = {
                enabled = it
                AdblockStore.enabled = it
            })
        }
        Spacer(Modifier.height(16.dp))
        Text(
            "累计清洗 ${AdblockStore.hits} 次 · 删广告段 ${AdblockStore.removedSegments} · " +
                "省下约 ${AdblockStore.savedSeconds / 60} 分钟",
            fontWeight = FontWeight.Medium,
        )
        Spacer(Modifier.height(20.dp))
        Text("自定义规则", fontSize = 16.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(4.dp))
        Text(
            "一行一条：host:域名片段 按域名拦截，其余按正则匹配分片地址，# 开头为注释。",
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp,
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = rules,
            onValueChange = { rules = it },
            modifier = Modifier.fillMaxWidth().height(140.dp),
            placeholder = { Text("host:ad.example.com\n/ads/") },
        )
        Spacer(Modifier.height(8.dp))
        Button(onClick = { AdblockStore.userRules = rules; refresh++ }) { Text("保存规则") }
        Spacer(Modifier.height(24.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("清洗日志", fontSize = 16.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            TextButton(onClick = { AdblockStore.clearStats(); refresh++ }) { Text("清空统计") }
        }
        val log = remember(refresh) { AdblockStore.log }
        if (log.isEmpty()) {
            Text("暂无记录", color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            log.forEach { Text(it, fontSize = 13.sp, modifier = Modifier.padding(vertical = 2.dp)) }
        }
    }
}
