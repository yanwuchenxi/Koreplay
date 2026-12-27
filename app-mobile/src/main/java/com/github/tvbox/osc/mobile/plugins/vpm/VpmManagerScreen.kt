package com.github.tvbox.osc.mobile.plugins.vpm

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * VPM 模块管理界面（宿主层，与 koreplugin 插件管理器并列）。
 * 安装走系统文件选择器，首次安装/发布者迁移必须经信任确认弹窗。
 */
@Composable
internal fun VpmManagerScreen(onBack: () -> Unit, initialUri: android.net.Uri? = null) {
    val context = LocalContext.current
    val modules by VpmRuntime.modules.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<VpmPendingInstall?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var uninstalling by remember { mutableStateOf<VpmModuleInfo?>(null) }
    var switchConfirm by remember { mutableStateOf<VpmModuleInfo?>(null) }
    var defaultConfirm by remember { mutableStateOf<VpmModuleInfo?>(null) }
    val enabledSkin = modules.firstOrNull { it.isSkin && it.enabled }
    val defaultHome = modules.firstOrNull { it.isDefaultHome }

    fun install(pendingInstall: VpmPendingInstall) {
        busy = true
        scope.launch {
            val error = withContext(Dispatchers.IO) {
                runCatching { VpmRuntime.commitInstall(pendingInstall) }.exceptionOrNull()
            }
            busy = false
            pending = null
            message = if (error == null) {
                "已安装 ${pendingInstall.info.name} ${pendingInstall.info.version}"
            } else {
                "安装失败：${error.message ?: error.javaClass.simpleName}"
            }
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { VpmRuntime.prepareInstall(uri) }
            }
            busy = false
            result.onSuccess { prepared ->
                if (prepared.firstInstall || prepared.signerChanged) {
                    pending = prepared
                } else {
                    install(prepared)
                }
            }.onFailure { error ->
                message = "无法安装：${error.message ?: error.javaClass.simpleName}"
            }
        }
    }

    // 外部打开/分享 .vpm 文件时直接进入验签与信任确认流程。
    LaunchedEffect(initialUri) {
        val uri = initialUri ?: return@LaunchedEffect
        busy = true
        val result = withContext(Dispatchers.IO) {
            runCatching { VpmRuntime.prepareInstall(uri) }
        }
        busy = false
        result.onSuccess { prepared ->
            if (prepared.firstInstall || prepared.signerChanged) {
                pending = prepared
            } else {
                install(prepared)
            }
        }.onFailure { error ->
            message = "无法安装：${error.message ?: error.javaClass.simpleName}"
        }
    }

    BackHandler(onBack = onBack)
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBack) { Text("返回") }
                Column(Modifier.weight(1f)) {
                    Text("VPM 模块", fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    Text(
                        "VodPlus 签名模块包（.vpm），与插件并行运行",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Button(
                    onClick = { picker.launch(arrayOf("*/*")) },
                    enabled = !busy,
                ) { Text(if (busy) "处理中" else "安装模块") }
            }
            Spacer(Modifier.height(12.dp))
            if (modules.isEmpty()) {
                Text(
                    "尚未安装 VPM 模块。点「安装模块」选择 .vpm 文件，验签通过后会展示发布者指纹供确认。",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(modules, key = { it.id }) { module ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(14.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(module.name, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        "${module.version} · ${module.kind} · ${module.id}",
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = module.enabled,
                                    onCheckedChange = { checked ->
                                        if (checked && module.isSkin && enabledSkin != null &&
                                            enabledSkin.id != module.id
                                        ) {
                                            switchConfirm = module
                                        } else {
                                            VpmRuntime.setEnabled(module.id, checked)
                                                ?.let { message = it }
                                        }
                                    },
                                )
                            }
                            val badges = buildList {
                                if (module.isSkin) add("完整皮肤")
                                if (module.isDefaultHome) add("默认首页")
                                if (module.handlerTypes.isNotEmpty()) {
                                    add("占用类型：" + module.handlerTypes.joinToString("、"))
                                }
                            }
                            if (badges.isNotEmpty()) {
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    badges.joinToString(" · "),
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                            if (module.description.isNotBlank()) {
                                Spacer(Modifier.height(6.dp))
                                Text(module.description, fontSize = 13.sp)
                            }
                            Text(
                                "发布者 ${module.developer.ifBlank { "未知" }} · 指纹 ${module.signer.take(16)}…",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (module.hasEntry && module.enabled) {
                                    OutlinedButton(onClick = {
                                        if (!VpmRuntime.openModuleSettings(context, module.id)) {
                                            message = "该模块没有独立设置页"
                                        }
                                    }) { Text("打开") }
                                }
                                if (module.isSkin && module.enabled) {
                                    if (module.isDefaultHome) {
                                        OutlinedButton(onClick = {
                                            VpmRuntime.setDefaultHome(module.id, false)
                                        }) { Text("取消默认首页") }
                                    } else {
                                        OutlinedButton(onClick = {
                                            if (defaultHome != null) {
                                                defaultConfirm = module
                                            } else {
                                                VpmRuntime.setDefaultHome(module.id, true)
                                            }
                                        }) { Text("设为默认首页") }
                                    }
                                }
                                OutlinedButton(onClick = { uninstalling = module }) {
                                    Text("卸载")
                                }
                            }
                            if (module.desktopRoute.isNotBlank() && module.enabled) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(onClick = {
                                        message = if (
                                            VpmRuntime.requestDesktopShortcut(context, module.id)
                                        ) {
                                            "已请求添加桌面入口，请在启动器确认"
                                        } else {
                                            "当前启动器不支持桌面入口"
                                        }
                                    }) { Text("桌面入口") }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    pending?.let { prepared ->
        val info = prepared.info
        AlertDialog(
            onDismissRequest = {
                VpmRuntime.discardInstall(prepared)
                pending = null
            },
            title = { Text(if (prepared.firstInstall) "信任并安装模块？" else "发布者已变更") },
            text = {
                Text(
                    buildString {
                        appendLine("${info.name} ${info.version}")
                        appendLine("类型：${info.kind}")
                        if (info.developer.isNotBlank()) appendLine("开发者：${info.developer}")
                        if (info.description.isNotBlank()) appendLine(info.description)
                        appendLine("发布者指纹：")
                        appendLine(info.signer.chunked(8).joinToString(" "))
                        append("模块代码将在本应用进程内运行，拥有与本软件相同的权限。仅安装你信任来源的模块。")
                    }
                )
            },
            confirmButton = {
                TextButton(onClick = { install(prepared) }) { Text("信任并安装") }
            },
            dismissButton = {
                TextButton(onClick = {
                    VpmRuntime.discardInstall(prepared)
                    pending = null
                }) { Text("取消") }
            },
        )
    }

    uninstalling?.let { module ->
        AlertDialog(
            onDismissRequest = { uninstalling = null },
            title = { Text("卸载 ${module.name}？") },
            text = { Text("模块包将被移除，模块数据保留，重新安装后可继续使用。") },
            confirmButton = {
                TextButton(onClick = {
                    VpmRuntime.uninstall(module.id)
                    uninstalling = null
                }) { Text("卸载") }
            },
            dismissButton = {
                TextButton(onClick = { uninstalling = null }) { Text("取消") }
            },
        )
    }

    switchConfirm?.let { module ->
        AlertDialog(
            onDismissRequest = { switchConfirm = null },
            title = { Text("切换完整皮肤？") },
            text = {
                Text(
                    "完整皮肤只能启用一个。启用「${module.name}」将停用" +
                        "「${enabledSkin?.name ?: "当前皮肤"}」" +
                        if (defaultHome != null && defaultHome.id != module.id) {
                            "，默认首页将转移到新皮肤。"
                        } else {
                            "。"
                        }
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    switchConfirm = null
                    VpmRuntime.switchSkin(module.id)?.let { message = it }
                }) { Text("切换皮肤") }
            },
            dismissButton = {
                TextButton(onClick = { switchConfirm = null }) { Text("取消") }
            },
        )
    }

    defaultConfirm?.let { module ->
        AlertDialog(
            onDismissRequest = { defaultConfirm = null },
            title = { Text("设为默认首页？") },
            text = {
                Text("默认首页将从「${defaultHome?.name ?: "官方首页"}」切换为「${module.name}」。")
            },
            confirmButton = {
                TextButton(onClick = {
                    defaultConfirm = null
                    VpmRuntime.setDefaultHome(module.id, true)
                }) { Text("设为默认首页") }
            },
            dismissButton = {
                TextButton(onClick = { defaultConfirm = null }) { Text("取消") }
            },
        )
    }

    message?.let { text ->
        AlertDialog(
            onDismissRequest = { message = null },
            title = { Text("VPM 模块") },
            text = { Text(text) },
            confirmButton = {
                TextButton(onClick = { message = null }) { Text("知道了") }
            },
        )
    }
}
