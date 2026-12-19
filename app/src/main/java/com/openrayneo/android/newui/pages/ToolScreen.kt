package com.openrayneo.android.newui.pages

import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.openrayneo.android.local.TimerService
import com.openrayneo.android.local.toolbox.Action
import com.openrayneo.android.local.toolbox.BlockDecl
import com.openrayneo.android.local.toolbox.BlockType
import com.openrayneo.android.local.toolbox.ItemDecl
import com.openrayneo.android.local.toolbox.ToolPrefs
import com.openrayneo.android.local.toolbox.ToolboxCatalog
import com.openrayneo.android.local.toolbox.ToolboxRepository
import com.openrayneo.android.local.toolbox.ToolShortcuts
import com.openrayneo.android.local.toolbox.tagsFromFilter
import com.openrayneo.android.newui.kit.GlowBackdrop
import com.openrayneo.android.newui.kit.InfoRow
import com.openrayneo.android.newui.kit.PillTone
import com.openrayneo.android.newui.kit.PrimaryPill
import com.openrayneo.android.newui.kit.QuietPill
import com.openrayneo.android.newui.kit.SoftCard
import com.openrayneo.android.newui.kit.StatusPill
import com.openrayneo.android.newui.kit.SubPageHeader
import com.openrayneo.android.newui.theme.LocalMonet
import com.openrayneo.android.newui.theme.MonetPalette
import org.json.JSONObject
import java.io.File

/**
 * 自制工具首屏（规划 v1.2 §4.2 / §10.1 M4 判据①④）。
 *
 * 只做一件事：把磁盘上的 module.json + items.json 渲染成可点界面。
 * - 11 种 block 全部有画法（text/card/list/checklist/stepper/timer/progress/image/button/kv/input）。
 * - 运行态只写 kv.json（stepper 计数、勾选、输入文本），绝不回写 items.json 的 state 分区——
 *   内容写通道（Agent）与运行态在文件层就分开，互不污染。
 * - action 只有 4 个：open / timer.start / timer.stop / log，全部有实现，没有"看起来能点但不响应"的假按钮。
 * - 读不到工具时给一张说明卡，不 blank、不崩。
 */
@Composable
internal fun ToolScreen(toolId: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val p = LocalMonet.current
    val loaded = remember(toolId) { ToolboxCatalog.load(context, toolId) }
    val repo = remember(toolId) { ToolboxRepository(ToolboxCatalog.toolsRoot(context)) }
    val prefs = remember { ToolPrefs(context) }
    val kv = remember(toolId) {
        mutableStateMapOf<String, String>().apply { putAll(repo.readKv(toolId)) }
    }

    LaunchedEffect(toolId) { prefs.markUsed(toolId) }

    if (loaded == null) {
        GlowBackdrop {
            Column(Modifier.fillMaxSize().statusBarsPadding()) {
                SubPageHeader("工具不可用", "可能已被移除，或文件损坏", onBack = onBack)
                SoftCard(Modifier.padding(16.dp)) {
                    Text("回助手页说一句重新做一个，或从「全部」里换个工具。", style = MaterialTheme.typography.bodyMedium, color = p.inkSoft)
                }
            }
        }
        return
    }

    val module = loaded.module
    val screens = module.screens

    // 条目可被「用户手动编辑」与「Agent 追加」两条通道改动，所以不直接读 loaded.items，改成本地状态。
    var items by remember(toolId) { mutableStateOf(loaded.items) }
    fun reloadItems() {
        items = ToolboxCatalog.load(context, toolId)?.items ?: emptyList()
    }
    var editing by remember(toolId) { mutableStateOf<ItemDecl?>(null) }
    // 非 null 表示正在新增；值是触发它的列表 block 的 filter，用来把标签一起带上。
    var adding by remember(toolId) { mutableStateOf<String?>(null) }
    var screenKey by remember(toolId) {
        mutableStateOf(if (screens.containsKey("home")) "home" else screens.keys.firstOrNull() ?: "")
    }
    var selectedId by remember(toolId) { mutableStateOf<String?>(null) }
    val screen = screens[screenKey]
    val homeKey = if (screens.containsKey("home")) "home" else screens.keys.firstOrNull() ?: screenKey

    // 返回键：子页先回首页，首页才返回助手页；且不能让系统把整个 App 退掉。
    BackHandler(enabled = true) {
        if (screenKey != homeKey) screenKey = homeKey else onBack()
    }

    fun persist() = runCatching { repo.writeKv(toolId, kv.toMap()) }
    fun setValue(key: String, value: String) {
        kv[key] = value
        persist()
    }

    /** "selected.state.cups" → 选中条目 id + 后缀；没有选中就返回 null（控件置灰不写错地方）。 */
    fun resolveTarget(target: String?): String? {
        if (target.isNullOrBlank()) return null
        if (!target.startsWith("selected.")) return target
        val id = selectedId ?: return null
        return "$id.${target.removePrefix("selected.")}"
    }

    fun intOf(key: String?): Int = key?.let { kv[it]?.toIntOrNull() } ?: 0

    fun filtered(items: List<ItemDecl>, filter: String?): List<ItemDecl> {
        if (filter.isNullOrBlank()) return items
        return items.filter { item ->
            filter.split(",").map { it.trim() }.filter { it.isNotEmpty() }.all { cond ->
                when {
                    cond.contains("!=") -> {
                        val pair = cond.split("!=", limit = 2)
                        item.tags.none { it == "${pair[0].trim()}=${pair[1].trim()}" }
                    }
                    cond.contains("=") -> {
                        val pair = cond.split("=", limit = 2)
                        item.tags.any { it == "${pair[0].trim()}=${pair[1].trim()}" }
                    }
                    else -> item.tags.contains(cond)
                }
            }
        }
    }

    fun runAction(block: BlockDecl) {
        when (block.action) {
            Action.OPEN -> block.screen?.let { if (screens.containsKey(it)) screenKey = it }
            Action.TIMER_START -> {
                val timerId = block.timerId ?: block.id.ifBlank { "t" }
                TimerService.start(toolId, timerId, block.seconds ?: 60L, block.label ?: module.name)
                    .onFailure { Toast.makeText(context, "计时没起来：${it.message}", Toast.LENGTH_SHORT).show() }
            }
            Action.TIMER_STOP -> {
                val timerId = block.timerId ?: block.id.ifBlank { "t" }
                TimerService.stop(toolId, timerId)
                    .onFailure { Toast.makeText(context, "没有在跑的计时", Toast.LENGTH_SHORT).show() }
            }
            Action.LOG -> {
                runCatching {
                    repo.appendRun(toolId, JSONObject()
                        .put("at", System.currentTimeMillis())
                        .put("action", "log")
                        .put("block", block.id)
                        .put("screen", screenKey))
                }
                Toast.makeText(context, "记下了", Toast.LENGTH_SHORT).show()
            }
            null -> Unit
        }
    }

    GlowBackdrop {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            SubPageHeader(
                title = module.name,
                subtitle = screen?.title ?: module.subtitle,
                onBack = onBack,
                action = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        QuietPill("钉桌面", onClick = {
                            if (!ToolShortcuts.isSupported(context)) {
                                Toast.makeText(context, "这个桌面不支持快捷方式", Toast.LENGTH_SHORT).show()
                            } else if (ToolShortcuts.isPinned(context, module.id)) {
                                Toast.makeText(context, "已经在桌面上了，要换图标先删桌面上那个", Toast.LENGTH_SHORT).show()
                            } else if (ToolShortcuts.pin(context, module.id, module.name, ToolboxCatalog.glyphOf(module))) {
                                Toast.makeText(context, "已发起，去桌面点「添加」", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(context, "钉不上去，可能被系统限制了", Toast.LENGTH_SHORT).show()
                            }
                        })
                        Spacer(Modifier.width(8.dp))
                        StatusPill("v${module.version}", PillTone.Accent)
                    }
                },
            )
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val blocks = screen?.blocks ?: emptyList()
                if (blocks.isEmpty()) {
                    item("empty") {
                        SoftCard {
                            Text("这个工具还没有内容。", style = MaterialTheme.typography.titleMedium, color = p.ink)
                            Text("点下面的「＋ 加一条」自己写，也可以回助手说一句让它加。", style = MaterialTheme.typography.bodySmall, color = p.inkFaint, modifier = Modifier.padding(top = 4.dp))
                        }
                    }
                }
                blocks.forEachIndexed { index, b ->
                    item(key = b.id.ifBlank { "b$index" }) {
                        when (b.type) {
                            BlockType.TEXT -> Text(
                                b.label ?: "",
                                style = MaterialTheme.typography.bodyMedium,
                                color = p.inkSoft,
                                modifier = Modifier.padding(horizontal = 4.dp),
                            )

                            BlockType.CARD -> SoftCard {
                                Text(b.label ?: "卡片", style = MaterialTheme.typography.titleMedium, color = p.ink)
                                val count = filtered(items, b.filter).size
                                if (count > 0) {
                                    Text("$count 条内容", style = MaterialTheme.typography.bodySmall, color = p.inkFaint, modifier = Modifier.padding(top = 2.dp))
                                }
                            }

                            BlockType.LIST -> {
                                val rows = filtered(items, b.filter)
                                SoftCard(padding = 6.dp) {
                                    if (rows.isEmpty()) {
                                        Text("还没有条目", style = MaterialTheme.typography.bodySmall, color = p.inkFaint, modifier = Modifier.padding(10.dp))
                                    }
                                    rows.forEachIndexed { i, item ->
                                        Row(
                                            Modifier.fillMaxWidth()
                                                .clip(RoundedCornerShape(14.dp))
                                                .clickable { selectedId = item.id; b.screen?.let { if (screens.containsKey(it)) screenKey = it } }
                                                .padding(start = 10.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Column(Modifier.weight(1f)) {
                                                Text(item.title, style = MaterialTheme.typography.bodyLarge, color = p.ink)
                                                if (item.meta.isNotBlank()) {
                                                    Text(item.meta, style = MaterialTheme.typography.bodySmall, color = p.inkFaint)
                                                }
                                            }
                                            // 手写条目的入口：点整行是「看细节」，点这里是「改/删」。
                                            Box(
                                                Modifier.size(36.dp).clip(CircleShape).clickable { editing = item },
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Text("⋯", style = MaterialTheme.typography.titleMedium, color = p.inkFaint)
                                            }
                                            Text("›", style = MaterialTheme.typography.titleMedium, color = p.inkFaint)
                                        }
                                        if (i < rows.lastIndex) {
                                            Box(Modifier.fillMaxWidth().height(1.dp).background(p.hairline))
                                        }
                                    }
                                }
                                if (b.source == null || b.source == "items") {
                                    QuietPill("＋ 加一条", onClick = { adding = b.filter ?: "" }, modifier = Modifier.padding(start = 2.dp))
                                }
                            }

                            BlockType.CHECKLIST -> {
                                val rows = filtered(items, b.filter)
                                SoftCard(padding = 6.dp) {
                                    if (rows.isEmpty()) {
                                        Text("还没有条目", style = MaterialTheme.typography.bodySmall, color = p.inkFaint, modifier = Modifier.padding(10.dp))
                                    }
                                    rows.forEachIndexed { i, item ->
                                        val key = "${item.id}.check"
                                        val checked = kv[key] == "1"
                                        Row(
                                            Modifier.fillMaxWidth()
                                                .clickable { setValue(key, if (checked) "0" else "1") }
                                                .padding(end = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            // 勾选框只做展示，点击交给整行，避免一次点击被处理两次。
                                            Checkbox(
                                                checked = checked,
                                                onCheckedChange = null,
                                                colors = CheckboxDefaults.colors(checkedColor = p.primary, uncheckedColor = p.inkFaint),
                                            )
                                            Column(Modifier.weight(1f)) {
                                                Text(
                                                    item.title,
                                                    style = MaterialTheme.typography.bodyLarge,
                                                    color = if (checked) p.inkFaint else p.ink,
                                                )
                                                if (item.meta.isNotBlank()) {
                                                    Text(item.meta, style = MaterialTheme.typography.bodySmall, color = p.inkFaint)
                                                }
                                            }
                                        }
                                        if (i < rows.lastIndex) {
                                            Box(Modifier.fillMaxWidth().height(1.dp).background(p.hairline))
                                        }
                                    }
                                }
                            }

                            BlockType.STEPPER -> {
                                val key = resolveTarget(b.target)
                                val value = intOf(key)
                                val max = b.max ?: 99
                                SoftCard {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Text(b.label ?: "计数", style = MaterialTheme.typography.titleMedium, color = p.ink)
                                            Text("$value / $max", style = MaterialTheme.typography.bodySmall, color = p.inkFaint)
                                        }
                                        StepButton("−", enabled = key != null && value > 0) {
                                            key?.let { setValue(it, (value - 1).coerceAtLeast(0).toString()) }
                                        }
                                        Spacer(Modifier.width(10.dp))
                                        StepButton("+", enabled = key != null && value < max) {
                                            key?.let { setValue(it, (value + 1).coerceAtMost(max).toString()) }
                                        }
                                    }
                                }
                            }

                            BlockType.TIMER -> TimerBlockView(toolId, b, p)

                            BlockType.SETS -> {
                                val item = items.firstOrNull { it.id == selectedId }
                                if (item == null) {
                                    Text(
                                        "先在列表里点一个动作，这里按组显示",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = p.inkFaint,
                                        modifier = Modifier.padding(horizontal = 4.dp),
                                    )
                                } else {
                                    val total = (b.max ?: 4).coerceIn(1, 12)
                                    val secs = b.seconds
                                    val done = (1..total).count { kv["${item.id}.set.$it"] == "1" }
                                    SoftCard(padding = 6.dp) {
                                        Row(
                                            Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(b.label ?: "组别", style = MaterialTheme.typography.titleMedium, color = p.ink, modifier = Modifier.weight(1f))
                                            Text("$done / $total 组", style = MaterialTheme.typography.bodySmall, color = p.inkFaint)
                                        }
                                        for (i in 1..total) {
                                            val key = "${item.id}.set.$i"
                                            val checked = kv[key] == "1"
                                            Row(
                                                Modifier.fillMaxWidth()
                                                    .clickable { setValue(key, if (checked) "0" else "1") }
                                                    .padding(end = 10.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Checkbox(
                                                    checked = checked,
                                                    onCheckedChange = null,
                                                    colors = CheckboxDefaults.colors(checkedColor = p.primary, uncheckedColor = p.inkFaint),
                                                )
                                                Text(
                                                    "第 $i 组",
                                                    style = MaterialTheme.typography.bodyLarge,
                                                    color = if (checked) p.inkFaint else p.ink,
                                                    modifier = Modifier.weight(1f),
                                                )
                                                if (secs != null) {
                                                    QuietPill("计时 ${formatClock(secs)}", onClick = {
                                                        TimerService.start(toolId, "${b.id}-$i", secs, "第 $i 组")
                                                            .onFailure { Toast.makeText(context, "计时没起来：${it.message}", Toast.LENGTH_SHORT).show() }
                                                    })
                                                }
                                            }
                                            if (i < total) {
                                                Box(Modifier.fillMaxWidth().height(1.dp).background(p.hairline))
                                            }
                                        }
                                    }
                                }
                            }

                            BlockType.PROGRESS -> {
                                val key = resolveTarget(b.target)
                                val value = intOf(key)
                                val max = (b.max ?: 8).coerceAtLeast(1)
                                val fraction = (value.toFloat() / max).coerceIn(0f, 1f)
                                SoftCard {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(b.label ?: "进度", style = MaterialTheme.typography.titleMedium, color = p.ink, modifier = Modifier.weight(1f))
                                        Text("$value / $max", style = MaterialTheme.typography.bodySmall, color = p.inkFaint)
                                    }
                                    Spacer(Modifier.height(10.dp))
                                    Box(
                                        Modifier.fillMaxWidth().height(8.dp)
                                            .clip(RoundedCornerShape(100.dp))
                                            .background(p.hairline),
                                    ) {
                                        Box(
                                            Modifier.fillMaxWidth(fraction).fillMaxHeight()
                                                .clip(RoundedCornerShape(100.dp))
                                                .background(p.primary),
                                        )
                                    }
                                }
                            }

                            BlockType.IMAGE -> {
                                val file = b.source?.let { File(loaded.dir, it) }
                                val bitmap = remember(file?.path) {
                                    if (file != null && file.exists()) runCatching { BitmapFactory.decodeFile(file.path) }.getOrNull() else null
                                }
                                if (bitmap != null) {
                                    SoftCard(padding = 8.dp) {
                                        Image(
                                            bitmap = bitmap.asImageBitmap(),
                                            contentDescription = b.label,
                                            contentScale = ContentScale.FillWidth,
                                            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)),
                                        )
                                    }
                                } else {
                                    Text(b.label ?: "（图片缺失）", style = MaterialTheme.typography.bodySmall, color = p.inkFaint, modifier = Modifier.padding(horizontal = 4.dp))
                                }
                            }

                            BlockType.BUTTON -> PrimaryPill(
                                text = b.label ?: "执行",
                                onClick = { runAction(b) },
                                enabled = b.action != null,
                                modifier = Modifier.fillMaxWidth(),
                            )

                            BlockType.KV -> {
                                val item = items.firstOrNull { it.id == selectedId } ?: items.firstOrNull()
                                if (item == null) {
                                    Text("没有条目可显示", style = MaterialTheme.typography.bodySmall, color = p.inkFaint, modifier = Modifier.padding(horizontal = 4.dp))
                                } else {
                                    SoftCard {
                                        Text(item.title, style = MaterialTheme.typography.titleMedium, color = p.ink)
                                        val keys = b.keys.ifEmpty { listOf("meta") }
                                        keys.forEach { k ->
                                            val value = when (k) {
                                                "title" -> item.title
                                                "meta" -> item.meta
                                                else -> kv["${item.id}.state.$k"] ?: item.state[k]?.toString() ?: "—"
                                            }
                                            InfoRow(k, value.ifBlank { "—" })
                                        }
                                    }
                                }
                            }

                            BlockType.INPUT -> {
                                val key = resolveTarget(b.target)
                                OutlinedTextField(
                                    value = key?.let { kv[it] } ?: "",
                                    onValueChange = { text ->
                                        key?.let { setValue(it, text.take(b.maxLength ?: 200)) }
                                    },
                                    label = { Text(b.label ?: "输入") },
                                    singleLine = true,
                                    enabled = key != null,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    adding?.let { filter ->
        val tagsHint = tagsFromFilter(filter)
        ItemEditorDialog(
            item = null,
            tagsHint = tagsHint,
            onDismiss = { adding = null },
            onSave = { title, meta ->
                val ok = repo.saveUserItem(toolId, null, title, meta, tagsHint) != null
                adding = null
                if (ok) reloadItems() else Toast.makeText(context, "标题不能为空，且不超过 40 字", Toast.LENGTH_SHORT).show()
            },
            onDelete = null,
        )
    }

    editing?.let { target ->
        ItemEditorDialog(
            item = target,
            tagsHint = emptyList(),
            onDismiss = { editing = null },
            onSave = { title, meta ->
                val ok = repo.saveUserItem(toolId, target.id, title, meta) != null
                editing = null
                if (ok) reloadItems() else Toast.makeText(context, "标题不能为空，且不超过 40 字", Toast.LENGTH_SHORT).show()
            },
            onDelete = {
                val ok = repo.deleteUserItem(toolId, target.id)
                editing = null
                reloadItems()
                Toast.makeText(context, if (ok) "已删除" else "没找到这一条", Toast.LENGTH_SHORT).show()
            },
        )
    }
}

/** 手动加/改一条：新增时只有标题必填，备注可空。保存后条目 locked=true，Agent 改不到。 */
@Composable
private fun ItemEditorDialog(
    item: ItemDecl?,
    tagsHint: List<String> = emptyList(),
    onDismiss: () -> Unit,
    onSave: (String, String) -> Unit,
    onDelete: (() -> Unit)?,
) {
    val p = LocalMonet.current
    var title by remember(item?.id) { mutableStateOf(item?.title ?: "") }
    var meta by remember(item?.id) { mutableStateOf(item?.meta ?: "") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = p.cardRaised,
        titleContentColor = p.ink,
        textContentColor = p.inkSoft,
        title = { Text(if (item == null) "加一条" else "改这一条", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it.take(40) },
                    label = { Text("动作 / 条目名") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = meta,
                    onValueChange = { meta = it.take(60) },
                    label = { Text("备注（可选，如 4 组 × 12 次 · 20kg）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (item == null && tagsHint.isNotEmpty()) {
                    Text(
                        "会带上标签：${tagsHint.joinToString("、")}（这样它能出现在当前列表里）",
                        style = MaterialTheme.typography.bodySmall,
                        color = p.inkFaint,
                    )
                }
                if (item != null) {
                    Text(
                        if (item.updatedBy == "user") "你手写的条目，Agent 不会改它" else "Agent 加的条目，改完就归你",
                        style = MaterialTheme.typography.bodySmall,
                        color = p.inkFaint,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(title, meta) }, enabled = title.isNotBlank()) { Text("保存", color = p.primary) }
        },
        dismissButton = {
            Row {
                if (onDelete != null) {
                    TextButton(onClick = onDelete) { Text("删除", color = p.danger) }
                }
                TextButton(onClick = onDismiss) { Text("取消", color = p.inkSoft) }
            }
        },
    )
}

@Composable
private fun StepButton(glyph: String, enabled: Boolean, onClick: () -> Unit) {
    val p = LocalMonet.current
    Box(
        Modifier.size(38.dp)
            .clip(CircleShape)
            .background(if (enabled) p.primarySoft else p.hairline)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            glyph,
            style = MaterialTheme.typography.titleLarge,
            color = if (enabled) p.primary else p.inkFaint,
        )
    }
}

@Composable
private fun TimerBlockView(moduleId: String, block: BlockDecl, p: MonetPalette) {
    val timerId = block.timerId ?: block.id.ifBlank { "t" }
    val flow = remember(moduleId, timerId) { TimerService.observeByOwner(moduleId) }
    val snaps by flow.collectAsState()
    val snap = snaps.firstOrNull { it.qualifiedId == "$moduleId.$timerId" }
    val left = ((snap?.remainingMs ?: 0L) / 1000).coerceAtLeast(0)
    val text = when (snap?.status) {
        TimerService.Status.RUNNING -> formatClock(left)
        TimerService.Status.PAUSED -> "已暂停 · ${formatClock(left)}"
        TimerService.Status.COMPLETED -> "已完成"
        TimerService.Status.CANCELLED -> "已取消"
        null -> if (block.seconds != null) "待开始 · ${formatClock(block.seconds)}" else "待开始"
    }
    SoftCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(block.label ?: "计时", style = MaterialTheme.typography.bodySmall, color = p.inkFaint)
                Text(
                    text,
                    style = MaterialTheme.typography.headlineSmall,
                    color = if (snap?.status == TimerService.Status.RUNNING) p.primary else p.ink,
                )
            }
            if (snap?.status == TimerService.Status.RUNNING || snap?.status == TimerService.Status.PAUSED) {
                QuietPill("停止", onClick = { TimerService.stop(moduleId, timerId) })
            }
        }
    }
}

private fun formatClock(seconds: Long): String {
    val m = seconds / 60
    val s = seconds % 60
    return "%d:%02d".format(m, s)
}