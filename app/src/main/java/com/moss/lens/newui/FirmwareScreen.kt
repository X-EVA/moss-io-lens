// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.moss.lens.newui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.moss.lens.newui.kit.QuietPill
import com.moss.lens.newui.kit.SubPageHeader
import com.moss.lens.AppModel
import com.moss.lens.BuildConfig
import com.moss.lens.BuiltinFirmware
import com.moss.lens.LinkPhase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * 固件升级 — the one screen in this app that can brick hardware, so it is built around the warning
 * rather than around the button: risk banner at the top, confirmation dialog with an explicit
 * acknowledgement before anything is sent, and the raw OTA state kept visible while it runs.
 *
 * The actual transfer is [com.moss.lens.OtaController] over the 0x09 channel, reached
 * through the same tools MCP exposes (`firmware_version` / `firmware_probe` / `firmware_push` /
 * `firmware_status` / `firmware_cancel`), so the UI and an external agent drive identical code.
 * The acknowledgement cannot be skipped from outside: an MCP `firmware_push` needs a one-shot
 * go-ahead for exactly this package, given here ([com.moss.lens.FirmwareConsent]).
 */
@Composable
internal fun FirmwareScreen(model: AppModel, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val connected = model.state.glasses.link.phase == LinkPhase.FULL
    val snapshot = model.state.deviceSettings
    val moss = model.state.mossFirmware

    val target = remember(ctx) { File(ctx.getExternalFilesDir(null), "firmware.zip") }
    var hash by remember { mutableStateOf<String?>(null) }
    val builtin = hash == BuiltinFirmware.SHA256
    var archiveName by remember { mutableStateOf("") }
    var archiveSize by remember { mutableLongStateOf(0L) }
    var version by remember { mutableStateOf("") }
    var status by remember { mutableStateOf(JSONObject()) }
    var note by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf("检查上次选包") }
    var askConfirm by remember { mutableStateOf(false) }
    // 同一个确认框两用：自己推，或只批准外部（MCP）把这个包推一次。
    var forExternal by remember { mutableStateOf(false) }
    var acked by remember { mutableStateOf(false) }
    val running = status.optBoolean("running")
    // 换包后不沿用上一个包的预检提示和安装结论：状态明确属于另一个包时不显示。
    val showStatus = running || status.optString("sha256").let { it.isBlank() || it == hash }
    val canSelect = busy.isBlank() && !running

    fun select(sha256: String, label: String) {
        hash = sha256
        val bundled = sha256 == BuiltinFirmware.SHA256
        archiveName = if (bundled) "内置包 ${BuiltinFirmware.VERSION}" else label
        archiveSize = target.length()
        version = if (bundled) BuiltinFirmware.VERSION else ""
    }

    LaunchedEffect(target) {
        val previous = withContext(Dispatchers.IO) {
            runCatching { BuiltinFirmware.identify(target) }.getOrNull()
        }
        if (previous != null) select(previous, "firmware.zip（上次选的包）")
        busy = ""
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null || !canSelect) return@rememberLauncherForActivityResult
        busy = "导入固件包"
        scope.launch {
            val res = runCatching {
                withContext(Dispatchers.IO) {
                    ctx.contentResolver.openInputStream(uri)?.use { BuiltinFirmware.replace(target, it) }
                        ?: throw IllegalStateException("读不到这个文件")
                }
            }
            busy = ""
            res.onSuccess {
                select(it, uri.lastPathSegment?.substringAfterLast('/') ?: "firmware.zip")
                note = "已导入 $archiveName，${sizeText(target.length())}"
            }.onFailure { note = "导入失败：${it.message}" }
        }
    }

    // 内置包：APK 里就带一份，点一下解到应用私有目录，后续预检/推送与手动选包同一条路径。
    fun useBuiltin() {
        if (!canSelect) return
        busy = "解出内置包"
        note = "正在解出内置包…"
        scope.launch {
            val res = runCatching {
                withContext(Dispatchers.IO) { BuiltinFirmware.ensure(ctx, target) }
            }
            busy = ""
            res.onSuccess { file ->
                select(BuiltinFirmware.SHA256, BuiltinFirmware.LABEL)
                note = "已解出内置包 ${sizeText(file.length())} · SHA-256 ${BuiltinFirmware.shortSha()}…"
            }.onFailure { note = "内置包解不出来：${it.message}" }
        }
    }

    // 传输过程中把眼镜回报的进度拉回来；不轮询的话用户只能看到一个按下去的按钮。
    LaunchedEffect(model.state.available) {
        while (model.state.available) {
            runCatching {
                model.service().runFirmwareTool("firmware_status", JSONObject()) { r -> r.onSuccess { status = it } }
            }
            delay(1500)
        }
    }

    fun packageArgs() = JSONObject().put("path", target.absolutePath).put("version", version)
        .put("sha256", checkNotNull(hash))

    fun tool(name: String, label: String, args: JSONObject = JSONObject()) {
        if (busy.isNotBlank()) return
        busy = label
        runCatching {
            model.service().runFirmwareTool(name, args) { r ->
                busy = ""
                r.onSuccess { out ->
                    if (out.has("stage")) status = out
                    note = when {
                        out.has("stage") -> ""
                        out.has("OsVersion") -> "$label：${out.optString("OsVersion")}"
                        else -> "$label：" + out.toString().take(200)
                    }
                }.onFailure { note = "$label 失败：${it.message}" }
            }
        }.onFailure {
            busy = ""
            note = "$label 失败：${it.message}"
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        SubPageHeader(
            title = "固件升级",
            subtitle = if (running) "正在处理 · 别断开连接" else "选包、预检、推送",
            onBack = onBack,
            action = { QuietPill("刷新状态", onClick = { tool("firmware_status", "刷新状态") }) },
        )

        // ---- 风险声明（页面第一屏就是它，不是折叠在设置深处）----
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(LensColors.Danger.copy(alpha = 0.10f))
                .border(1.dp, LensColors.Danger.copy(alpha = 0.55f), RoundedCornerShape(14.dp))
                .padding(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Warning, null, tint = LensColors.Danger, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(10.dp))
                Text(
                    "风险声明 · 先读再刷",
                    style = MaterialTheme.typography.titleMedium,
                    color = LensColors.Danger,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Spacer(Modifier.height(10.dp))
            listOf(
                "刷固件是这个 App 里唯一可能把眼镜写坏的操作。中途断连、断电、或包不匹配，都可能让眼镜卡在传输页，严重时进不了系统。",
                "本项目的自建固件没有在真机上验证过一次，只在 Renode 台架上跑通过最小握手。刷它等于自己当第一个测试者。",
                "刷入非官方固件后，官方保修可能不再受理，且雷鸟没有公开的回滚通道。原厂包能不能刷回去，本项目不保证。",
                "固件协议是从 1.0.8.13 逆向来的，官方一次 OTA 就可能让它全部失效；失效后的报错可能看起来像硬件故障。",
                "随 App 分发的内置包是同一份自建固件：它只省掉「找包」这一步，风险与本页声明完全相同，不是官方包。",
                "点下“确认推送”之后，设备损坏、数据丢失、保修失效以及由此产生的任何后果，全部由你自己承担，与本项目作者无关。",
            ).forEach { line ->
                Row(Modifier.padding(vertical = 3.dp)) {
                    Text("·", color = LensColors.Danger, style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.width(6.dp))
                    Text(line, style = MaterialTheme.typography.bodySmall, color = LensColors.Text)
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "完整条款见仓库 README 的「风险声明」一节。不认同其中任何一条，请不要使用本页。",
                style = MaterialTheme.typography.labelSmall,
                color = LensColors.TextFaint,
            )
        }

        // ---- 设备现状 ----
        LensCard {
            Text("当前状态", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(6.dp))
            val fw = snapshot.settings.optString("firmwareVersion").ifBlank { "—" }
            Text("眼镜固件 $fw", style = MaterialTheme.typography.bodyMedium, color = LensColors.Text)
            Text(
                when {
                    moss.found -> "Moss 扩展：${moss.edition}${if (moss.firmwareVersion.isNotBlank()) " · ${moss.firmwareVersion}" else ""}"
                    moss.busy -> "Moss 扩展：检测中…"
                    connected -> "Moss 扩展：未检测到"
                    else -> "Moss 扩展：眼镜未连接"
                },
                style = MaterialTheme.typography.bodySmall,
                color = LensColors.TextMuted,
            )
            Text("本机 Moss ${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）", style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted)
            Text(
                if (connected) "链路正常，可以开始预检" else "本地预检无需连接，推送前请连接眼镜",
                style = MaterialTheme.typography.bodySmall,
                color = if (connected) LensColors.Success else LensColors.Warning,
                modifier = Modifier.padding(top = 4.dp),
            )
            Row {
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { tool("firmware_version", "查询版本") }, enabled = connected && canSelect) {
                    Text("查询固件版本", color = if (connected) LensColors.Accent else LensColors.TextFaint)
                }
            }
        }

        // ---- 包与版本 ----
        LensCard {
            Text("固件包", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(6.dp))
            // 随 App 分发的自建包：不用去别处找包，但它同样没在真机验证过。
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(LensColors.Accent.copy(alpha = 0.08f))
                    .border(1.dp, LensColors.Accent.copy(alpha = 0.30f), RoundedCornerShape(12.dp))
                    .padding(12.dp),
            ) {
                Text("内置 ${BuiltinFirmware.LABEL}（随 App 分发）", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                Text(
                    "${sizeText(BuiltinFirmware.SIZE)} · SHA-256 ${BuiltinFirmware.shortSha()}… · 原厂 1.0.8.13 + Glassly r111 模块",
                    style = MaterialTheme.typography.labelSmall,
                    color = LensColors.TextFaint,
                )
                Text(
                    "内置只是省了找包这一步：它是自建包，同样没有真机验证，刷坏的风险一分不少。",
                    style = MaterialTheme.typography.labelSmall,
                    color = LensColors.Warning,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { useBuiltin() }, enabled = canSelect) {
                        Text(
                            when {
                                busy == "解出内置包" -> "解包中…"
                                builtin -> "重新解出内置包"
                                else -> "使用内置包"
                            },
                            color = LensColors.Accent,
                        )
                    }
                    if (builtin) {
                        Text("当前就是内置包", style = MaterialTheme.typography.labelSmall, color = LensColors.Success)
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            if (hash != null) {
                Text(archiveName.ifBlank { "firmware.zip" }, style = MaterialTheme.typography.bodyMedium)
                Text(
                    "${sizeText(archiveSize)} · " + if (builtin) "内置包已解到私有目录" else target.absolutePath.replace("/storage/emulated/0/Android/data/", "…/"),
                    style = MaterialTheme.typography.labelSmall,
                    color = LensColors.TextFaint,
                )
            } else {
                Text("还没有选包", style = MaterialTheme.typography.bodyMedium, color = LensColors.TextMuted)
                Text(
                    "点上面的「使用内置包」，或者选官方/自建的 Strix OS zip（里面要有 OtaFileInfo.json），会复制到应用私有目录再传。",
                    style = MaterialTheme.typography.labelSmall,
                    color = LensColors.TextFaint,
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(onClick = { picker.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) }, enabled = canSelect) {
                    Text(if (busy == "导入固件包") "导入中…" else "选择其他固件包", color = LensColors.Accent)
                }
                if (hash != null) {
                    TextButton(onClick = {
                        if (!target.exists() || target.delete()) {
                            hash = null
                            archiveName = ""
                            archiveSize = 0L
                            version = ""
                            note = "已清空固件包"
                        } else note = "清空固件包失败"
                    }, enabled = canSelect) { Text("清空", color = LensColors.TextMuted) }
                }
            }
            Spacer(Modifier.height(4.dp))
            OutlinedTextField(
                value = version,
                onValueChange = { version = it.trim() },
                label = { Text("包版本号（写进 OtaVersion，如 1.0.8.13）") },
                singleLine = true,
                enabled = canSelect && !builtin,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // ---- 传输 ----
        LensCard {
            Text("推送", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(6.dp))
            val stage = if (showStatus) status.optString("stage") else "idle"
            val progress = status.optInt("progress", 0)
            Text(
                "阶段：" + stageLabel(stage) + if (status.optBoolean("running")) " · $progress%" else "",
                style = MaterialTheme.typography.bodySmall,
                color = if (stage == "failed") LensColors.Danger else LensColors.Text,
            )
            if (running) {
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
                val sent = status.optLong("sent"); val total = status.optLong("total")
                // 眼镜重传同一分片时累计发送量会超过清单总量，显示值压在总量上，避免看着像传超了。
                if (total > 0) Text("${sizeText(sent.coerceAtMost(total))} / ${sizeText(total)}", style = MaterialTheme.typography.labelSmall, color = LensColors.TextFaint)
            }
            status.optString("error").takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = LensColors.Danger)
            }
            // completed 只是版本号对上了。内置包与原厂同号，结论看重连后的 Glassly 身份。
            status.optString("outcome").takeIf { showStatus && it.isNotBlank() }?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = when (status.optString("proof")) {
                        "confirmed" -> LensColors.Success
                        "contradicted" -> LensColors.Danger
                        "unproven" -> LensColors.Warning
                        else -> LensColors.TextMuted
                    },
                )
            }
            status.optString("detail").takeIf { showStatus && it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.labelSmall, color = LensColors.TextMuted)
            }
            if (note.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(note, style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted)
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(
                    onClick = {
                        tool("firmware_probe", "本地预检", packageArgs())
                    },
                    enabled = hash != null && canSelect,
                ) { Text("本地预检", color = if (hash != null) LensColors.Accent else LensColors.TextFaint) }
                TextButton(
                    onClick = { acked = false; forExternal = false; askConfirm = true },
                    enabled = hash != null && version.isNotBlank() && canSelect,
                ) { Text("开始推送", color = if (hash != null && version.isNotBlank()) LensColors.Danger else LensColors.TextFaint) }
                if (running && stage !in setOf("installing", "verifying")) {
                    TextButton(enabled = busy.isBlank(), onClick = { tool("firmware_cancel", "取消升级") }) { Text("中止", color = LensColors.Warning) }
                }
            }
            // 外部（MCP）推固件前，必须先在这里拿到许可；许可绑定到上面选中的这个包。
            val externalMs = status.optLong("externalPushMs")
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (externalMs > 0) {
                    Text(
                        "已允许外部 Agent（MCP）把 SHA-256 ${status.optString("externalPushSha").take(12)}… 推送一次，剩 ${(externalMs + 59_999) / 60_000} 分钟",
                        style = MaterialTheme.typography.labelSmall,
                        color = LensColors.Warning,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { runCatching { model.service().revokeExternalFirmwarePush() } }) {
                        Text("撤销", color = LensColors.Warning)
                    }
                } else {
                    TextButton(
                        onClick = { acked = false; forExternal = true; askConfirm = true },
                        enabled = hash != null && canSelect,
                    ) { Text("允许外部 Agent（MCP）推送一次", color = if (hash != null) LensColors.Warning else LensColors.TextFaint) }
                }
            }
            Text(
                "本地预检只校验包内容。确认推送后才检查眼镜版本、电量、空间和空闲状态。安装后请保持蓝牙开启，App 会持续找这副眼镜最长 15 分钟，重连后核对版本号；内置包与原厂同为 ${BuiltinFirmware.VERSION}，还要再核对它的身份串 ${BuiltinFirmware.IDENT}。",
                style = MaterialTheme.typography.labelSmall,
                color = LensColors.TextFaint,
            )
        }

        Spacer(Modifier.height(24.dp))
    }

    if (askConfirm) {
        AlertDialog(
            onDismissRequest = { askConfirm = false },
            title = { Text(if (forExternal) "允许外部 Agent 把固件写进眼镜？" else "确认把固件写进眼镜？", color = LensColors.Danger) },
            text = {
                // 字号调大或屏幕窄时正文会超出对话框：让它能滚动，风险确认的勾选框不会被裁掉。
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        if (forExternal) "你即将允许持有 MCP 令牌的外部 Agent 把 ${archiveName.ifBlank { "选中的固件包" }}（${sizeText(archiveSize)}）推到眼镜：只限这一个包、只限一次、10 分钟内有效，眼镜断开即失效。它什么时候开始由对方决定。"
                        else "你即将把 ${archiveName.ifBlank { "选中的固件包" }}（${sizeText(archiveSize)}）推到眼镜，版本号写 $version。",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (!builtin) {
                        Text("所选文件 SHA-256 ${hash?.take(12)}…", style = MaterialTheme.typography.bodySmall)
                    }
                    if (builtin) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "本次用的是 App 内置的自建包：原厂 1.0.8.13 的 nuttx_ap 加上 Glassly r111 模块，SHA-256 ${BuiltinFirmware.shortSha()}…。带包不等于安全，它同样没有真机验证。",
                            style = MaterialTheme.typography.bodySmall,
                            color = LensColors.Warning,
                        )
                    }
                    // 内置包是按 1.0.8.13 的分区布局打的。眼镜不在这个版本上时，安装器还要先做一次
                    // 分区迁移（官方升级也走它），这条路径本项目既没有台架也没有真机证据。
                    val running = snapshot.settings.optString("firmwareVersion")
                    // 按完整的版本号比，不按「包含」：1.0.8.130 不是 1.0.8.13。
                    val runningVersion = Regex("""\d+(\.\d+)+""").find(running)?.value
                    if (builtin && runningVersion != BuiltinFirmware.VERSION) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            if (runningVersion == null) "还没读到眼镜当前的固件版本，无法判断这是不是跨版本刷入。内置包基于原厂 ${BuiltinFirmware.VERSION}；眼镜不在这个版本上时，安装器还会做分区迁移，这条路径本项目没有任何台架或真机证据。先在上面点「查询版本」。"
                            else "眼镜当前固件是 $running，内置包基于原厂 ${BuiltinFirmware.VERSION}：跨版本刷入会连同安装器的分区迁移一起发生，这条路径本项目没有任何台架或真机证据。",
                            style = MaterialTheme.typography.bodySmall,
                            color = LensColors.Danger,
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "这不可逆：传输出错可能让眼镜停在传输页甚至无法开机；官方保修可能因此失效；本项目没有真机验证过这套流程，也不能保证刷得回去。",
                        style = MaterialTheme.typography.bodySmall,
                        color = LensColors.Danger,
                    )
                    Spacer(Modifier.height(10.dp))
                    if (!connected) {
                        Text(
                            "眼镜现在没连上，读完点取消回去配对；连上之后这个按钮才会亮。",
                            style = MaterialTheme.typography.labelSmall,
                            color = LensColors.Warning,
                        )
                        Spacer(Modifier.height(6.dp))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = acked, onCheckedChange = { acked = it })
                        Text("我已读完风险声明，知晓可能变砖、失去保修，并自行承担全部后果", style = MaterialTheme.typography.labelSmall)
                    }
                }
            },
            confirmButton = {
                if (forExternal) {
                    TextButton(
                        onClick = {
                            askConfirm = false
                            // 许可在不在，由上面那一行按服务的实时状态显示；这里不另写一条会过期的提示。
                            runCatching { model.service().allowExternalFirmwarePush(checkNotNull(hash)) }
                                .onSuccess { note = "" }
                                .onFailure { note = "没有记下许可：${it.message}" }
                        },
                        enabled = acked && connected && canSelect && hash != null,
                    ) { Text("允许一次", color = if (acked) LensColors.Danger else LensColors.TextFaint) }
                } else {
                    TextButton(
                        onClick = {
                            askConfirm = false
                            tool(
                                "firmware_push", "开始推送",
                                packageArgs(),
                            )
                        },
                        enabled = acked && connected && canSelect && hash != null && version.isNotBlank(),
                    ) { Text("确认推送", color = if (acked && connected) LensColors.Danger else LensColors.TextFaint) }
                }
            },
            dismissButton = { TextButton(onClick = { askConfirm = false }) { Text("取消", color = LensColors.TextMuted) } },
        )
    }
}

private fun sizeText(bytes: Long): String = when {
    bytes <= 0 -> "0 B"
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.0f KB".format(bytes / 1024.0)
    else -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
}

private fun stageLabel(stage: String): String = when (stage) {
    "idle" -> "空闲"
    "preparing" -> "解包准备"
    "ready" -> "本地固件包校验通过"
    "preflightVersion" -> "核对版本"
    "preflightBattery" -> "查电量"
    "preflightSpace" -> "查空间"
    "preflightIdle" -> "查是否在充电/空闲"
    "openingTransferPage" -> "让眼镜进传输页"
    "waitingRequest" -> "等眼镜要清单"
    "sendingVersion" -> "回版本号"
    "transferring" -> "正在传包"
    "installing" -> "安装中，等待重启重连（最长 15 分钟）"
    "verifying" -> "正在核对重启后的系统版本"
    "completed" -> "眼镜已重连，系统版本号已确认"
    "accepted" -> "已接收"
    "cancelled" -> "已中止"
    "failed" -> "失败"
    else -> stage.ifBlank { "未知" }
}
