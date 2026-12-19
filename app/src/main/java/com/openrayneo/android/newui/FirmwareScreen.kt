// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android.newui

import android.content.Context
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
import com.openrayneo.android.newui.kit.QuietPill
import com.openrayneo.android.newui.kit.SubPageHeader
import com.openrayneo.android.AppModel
import com.openrayneo.android.BuildConfig
import com.openrayneo.android.BuiltinFirmware
import com.openrayneo.android.LinkPhase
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
 * The actual transfer is [com.openrayneo.android.OtaController] over the 0x09 channel, reached
 * through the same tools MCP exposes (`firmware_version` / `firmware_probe` / `firmware_push` /
 * `firmware_status` / `firmware_cancel`), so the UI and an external agent drive identical code.
 */
@Composable
internal fun FirmwareScreen(model: AppModel, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val connected = model.state.glasses.link.phase == LinkPhase.FULL
    val snapshot = model.state.deviceSettings
    val moss = model.state.mossFirmware

    val target = File(ctx.getExternalFilesDir(null), "firmware.zip")
    var archive by remember { mutableStateOf(if (target.isFile && looksLikeOta(target)) target else null) }
    var archiveName by remember {
        mutableStateOf(
            if (target.isFile && looksLikeOta(target)) {
                if (target.length() == BuiltinFirmware.SIZE) "内置包 ${BuiltinFirmware.VERSION}" else "firmware.zip（上次选的包）"
            } else "",
        )
    }
    var source by remember {
        mutableStateOf(
            if (target.isFile && looksLikeOta(target)) {
                if (target.length() == BuiltinFirmware.SIZE) "builtin" else "file"
            } else "",
        )
    }
    var builtinReady by remember { mutableStateOf(target.isFile && target.length() == BuiltinFirmware.SIZE) }
    var version by remember { mutableStateOf("1.0.8.13") }
    var status by remember { mutableStateOf(JSONObject()) }
    var note by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf("") }
    var askConfirm by remember { mutableStateOf(false) }
    var acked by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf(0L) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = "导入固件包"
        scope.launch {
            val res = runCatching {
                withContext(Dispatchers.IO) {
                    val tmp = File(ctx.getExternalFilesDir(null), "firmware.zip.part")
                    val size = ctx.contentResolver.openInputStream(uri)?.use { input ->
                        tmp.outputStream().use { out -> input.copyTo(out) }
                    } ?: throw IllegalStateException("读不到这个文件")
                    if (target.isFile) target.delete()
                    tmp.renameTo(target)
                    size
                }
            }
            busy = ""
            res.onSuccess {
                copied = it
                archive = target
                archiveName = uri.lastPathSegment?.substringAfterLast('/') ?: "firmware.zip"
                source = "file"
                builtinReady = it == BuiltinFirmware.SIZE
                note = "已导入 ${archiveName.ifBlank { "固件包" }}，${sizeText(it)}"
            }.onFailure { note = "导入失败：${it.message}" }
        }
    }

    // 内置包：APK 里就带一份，点一下解到应用私有目录，后续预检/推送与手动选包同一条路径。
    fun useBuiltin() {
        if (busy.isNotBlank()) return
        busy = "解出内置包"
        note = "正在解出内置包…"
        scope.launch {
            val res = runCatching {
                withContext(Dispatchers.IO) { BuiltinFirmware.ensure(ctx, target) }
            }
            busy = ""
            res.onSuccess { file ->
                archive = file
                archiveName = "内置包 ${BuiltinFirmware.VERSION}"
                source = "builtin"
                builtinReady = true
                version = BuiltinFirmware.VERSION
                note = "已解出内置包 ${sizeText(file.length())} · SHA-256 ${BuiltinFirmware.shortSha()}…"
            }.onFailure { note = "内置包解不出来：${it.message}" }
        }
    }

    // 传输过程中把眼镜回报的进度拉回来；不轮询的话用户只能看到一个按下去的按钮。
    LaunchedEffect(connected) {
        while (true) {
            if (connected) {
                runCatching {
                    model.service().runTool("firmware_status", JSONObject()) { r -> r.onSuccess { status = it } }
                }
            }
            delay(1500)
        }
    }

    fun tool(name: String, label: String, args: JSONObject = JSONObject()) {
        if (busy.isNotBlank()) return
        busy = label
        model.attempt {
            model.service().runTool(name, args) { r ->
                busy = ""
                r.onSuccess { out ->
                    if (out.has("stage")) status = out
                    note = "$label：" + describe(out)
                }.onFailure { note = "$label 失败：${it.message}" }
            }
        }
    }

    val running = status.optString("stage") in setOf("preparing", "preflightVersion", "preflightBattery", "preflightSpace", "preflightIdle", "openingTransferPage", "waitingRequest", "sendingVersion", "transferring", "installing")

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
                    connected -> "Moss 扩展：未检测到（原厂固件）"
                    else -> "Moss 扩展：眼镜未连接"
                },
                style = MaterialTheme.typography.bodySmall,
                color = LensColors.TextMuted,
            )
            Text("本机 Moss ${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）", style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted)
            Text(
                if (connected) "链路正常，可以开始预检" else "眼镜未完整连接，先回眼镜页连上",
                style = MaterialTheme.typography.bodySmall,
                color = if (connected) LensColors.Success else LensColors.Warning,
                modifier = Modifier.padding(top = 4.dp),
            )
            Row {
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { tool("firmware_version", "查询版本") }, enabled = connected && busy.isBlank()) {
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
                    "${sizeText(BuiltinFirmware.SIZE)} · SHA-256 ${BuiltinFirmware.shortSha()}… · 原厂 1.0.8.13 + Moss 扩展",
                    style = MaterialTheme.typography.labelSmall,
                    color = LensColors.TextFaint,
                )
                Text(
                    "内置只是省了找包这一步：它是自建包，同样没有真机验证，刷坏的风险一分不少。",
                    style = MaterialTheme.typography.labelSmall,
                    color = LensColors.Warning,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { useBuiltin() }, enabled = busy.isBlank()) {
                        Text(
                            when {
                                busy == "解出内置包" -> "解包中…"
                                source == "builtin" -> "重新解出内置包"
                                builtinReady -> "用内置包（已在私有目录）"
                                else -> "使用内置包"
                            },
                            color = LensColors.Accent,
                        )
                    }
                    if (source == "builtin") {
                        Text("当前就是内置包", style = MaterialTheme.typography.labelSmall, color = LensColors.Success)
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            if (archive != null) {
                Text(archiveName.ifBlank { "firmware.zip" }, style = MaterialTheme.typography.bodyMedium)
                Text(
                    "${sizeText(archive!!.length())} · " + if (source == "builtin") "内置包已解到私有目录" else archive!!.absolutePath.replace("/storage/emulated/0/Android/data/", "…/"),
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
                TextButton(onClick = { picker.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) }, enabled = busy.isBlank() || busy == "导入固件包") {
                    Text(if (busy == "导入固件包") "导入中…" else "选择其他固件包", color = LensColors.Accent)
                }
                if (archive != null) {
                    TextButton(onClick = {
                        runCatching { target.delete() }
                        archive = null; archiveName = ""; source = ""; builtinReady = false; note = "已清空固件包"
                    }, enabled = busy.isBlank()) { Text("清空", color = LensColors.TextMuted) }
                }
            }
            Spacer(Modifier.height(4.dp))
            OutlinedTextField(
                value = version,
                onValueChange = { version = it.trim() },
                label = { Text("包版本号（写进 OtaVersion，如 1.0.8.13）") },
                singleLine = true,
                enabled = busy.isBlank(),
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // ---- 传输 ----
        LensCard {
            Text("推送", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(6.dp))
            val stage = status.optString("stage")
            val progress = status.optInt("progress", 0)
            Text(
                "阶段：" + stageLabel(stage) + if (status.optBoolean("running")) " · $progress%" else "",
                style = MaterialTheme.typography.bodySmall,
                color = if (stage == "failed") LensColors.Danger else LensColors.Text,
            )
            if (status.optBoolean("running")) {
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
                val sent = status.optLong("sent"); val total = status.optLong("total")
                if (total > 0) Text("${sizeText(sent)} / ${sizeText(total)}", style = MaterialTheme.typography.labelSmall, color = LensColors.TextFaint)
            }
            status.optString("error").takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = LensColors.Danger)
            }
            status.optString("detail").takeIf { it.isNotBlank() }?.let {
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
                        tool("firmware_probe", "预检", JSONObject().put("path", target.absolutePath).put("version", version))
                    },
                    enabled = connected && archive != null && busy.isBlank() && !running,
                ) { Text("预检（不传包）", color = if (connected && archive != null) LensColors.Accent else LensColors.TextFaint) }
                TextButton(
                    onClick = { acked = false; askConfirm = true },
                    enabled = archive != null && busy.isBlank() && !running,
                ) { Text("开始推送", color = if (archive != null) LensColors.Danger else LensColors.TextFaint) }
                if (running) {
                    TextButton(onClick = { tool("firmware_cancel", "取消升级") }) { Text("中止", color = LensColors.Warning) }
                }
            }
            Text(
                "传完不会自动装完：眼镜自己重启进校验，进度用「状态」看。中途不要关蓝牙、不要离开眼镜。",
                style = MaterialTheme.typography.labelSmall,
                color = LensColors.TextFaint,
            )
        }

        Spacer(Modifier.height(24.dp))
    }

    if (askConfirm) {
        AlertDialog(
            onDismissRequest = { askConfirm = false },
            title = { Text("确认把固件写进眼镜？", color = LensColors.Danger) },
            text = {
                Column {
                    Text(
                        "你即将把 ${archiveName.ifBlank { "选中的固件包" }}（${sizeText(archive?.length() ?: copied)}）推到眼镜，版本号写 $version。",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (source == "builtin") {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "本次用的是 App 内置的自建包：原厂 1.0.8.13 打上 Moss 扩展，SHA-256 ${BuiltinFirmware.shortSha()}…。带包不等于安全，它同样没有真机验证。",
                            style = MaterialTheme.typography.bodySmall,
                            color = LensColors.Warning,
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
                TextButton(
                    onClick = {
                        askConfirm = false
                        tool(
                            "firmware_push", "开始推送",
                            JSONObject().put("path", target.absolutePath).put("version", version),
                        )
                    },
                    enabled = acked && connected,
                ) { Text("确认推送", color = if (acked && connected) LensColors.Danger else LensColors.TextFaint) }
            },
            dismissButton = { TextButton(onClick = { askConfirm = false }) { Text("取消", color = LensColors.TextMuted) } },
        )
    }
}

/** 残留的 firmware.zip 只有当它真的是一份 OTA 包（根上有 OtaFileInfo.json）时才认。 */
private fun looksLikeOta(file: File): Boolean = runCatching {
    java.util.zip.ZipFile(file).use { zip ->
        zip.entries().asSequence().any { File(it.name).name == "OtaFileInfo.json" }
    }
}.getOrDefault(false)

private fun sizeText(bytes: Long): String = when {
    bytes <= 0 -> "0 B"
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.0f KB".format(bytes / 1024.0)
    else -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
}

private fun stageLabel(stage: String): String = when (stage) {
    "idle" -> "空闲"
    "preparing" -> "解包准备"
    "ready" -> "预检完成，等待开始"
    "preflightVersion" -> "核对版本"
    "preflightBattery" -> "查电量"
    "preflightSpace" -> "查空间"
    "preflightIdle" -> "查是否在充电/空闲"
    "openingTransferPage" -> "让眼镜进传输页"
    "waitingRequest" -> "等眼镜要清单"
    "sendingVersion" -> "回版本号"
    "transferring" -> "正在传包"
    "installing" -> "眼镜校验/安装"
    "accepted" -> "已接收"
    "cancelled" -> "已中止"
    "failed" -> "失败"
    else -> stage.ifBlank { "未知" }
}

private fun describe(out: JSONObject): String {
    val stage = out.optString("stage")
    if (stage.isBlank()) return out.toString().take(200)
    val cur = out.optString("currentVersion")
    val err = out.optString("error")
    return stageLabel(stage) +
        (if (cur.isNotBlank()) " · 眼镜=$cur" else "") +
        (if (err.isNotBlank()) " · $err" else "")
}