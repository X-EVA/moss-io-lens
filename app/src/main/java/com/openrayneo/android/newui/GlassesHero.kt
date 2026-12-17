// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android.newui

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openrayneo.android.GlassesPose
import com.openrayneo.android.R

/**
 * Glasses tab, four bands top to bottom:
 *
 *   1. the iO product shot (a single still) — the pose text under the title is the link state,
 *   2. a faint copy of the current lens frame sitting on the right lens, like a reflection,
 *   3. the same frame at 1:1 (540x220), which is what the lens actually draws,
 *   4. two switches that map to the lens features.
 *
 * Tap the glasses to connect or disconnect, long-press to open the mirror.
 */
@Composable
internal fun GlassesHero(
    pose: GlassesPose,
    connected: Boolean,
    linkText: String,
    displayText: String,
    mirrorActive: Boolean,
    lyricsOn: Boolean,
    navOn: Boolean,
    preview: Bitmap?,
    error: String? = null,
    devices: List<com.openrayneo.android.RayneoConnection.Device> = emptyList(),
    onPickDevice: (com.openrayneo.android.RayneoConnection.Device, Boolean) -> Unit = { _, _ -> },
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onToggleMirror: () -> Unit,
    onSetFeatures: (Boolean, Boolean) -> Unit,
) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        val form = LocalLensForm.current
        val heroHeight = when (form) {
            LensForm.SHORT -> 136.dp
            LensForm.COMPACT -> 228.dp
            else -> 208.dp
        }
        Row(
            Modifier.fillMaxWidth().padding(
                start = 20.dp,
                end = 20.dp,
                top = if (form == LensForm.SHORT) 10.dp else 20.dp,
                bottom = 4.dp,
            ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("眼镜", style = MaterialTheme.typography.headlineLarge)
                Text(
                    when (pose) {
                        GlassesPose.Connected -> "已连接 · 镜屏${if (mirrorActive) "运行中" else "待机"}"
                        GlassesPose.Connecting -> "连接中…"
                        GlassesPose.Resting -> "未连接"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = when (pose) {
                        GlassesPose.Connected -> LensColors.Success
                        GlassesPose.Connecting -> LensColors.Accent
                        GlassesPose.Resting -> LensColors.Warning
                    },
                )
            }
            Box(
                Modifier.size(8.dp).clip(CircleShape)
                    .background(if (connected) LensColors.Success else LensColors.TextFaint)
            )
        }

        // 1 + 2: the glasses themselves, with the lens showing what it would show.
        BoxWithConstraints(
            Modifier
                .fillMaxWidth()
                .height(heroHeight)
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(
                    Brush.verticalGradient(
                        listOf(LensColors.SurfaceAlt, LensColors.Surface, LensColors.Base)
                    )
                )
                .combinedClickable(
                    onClick = { if (connected) onDisconnect() else onConnect() },
                    onLongClick = onToggleMirror,
                ),
        ) {
            // One still product shot. No live 3D, no baked clip: the model we had read as a cheap
            // toy and the animation cost far more attention than it earned.
            com.openrayneo.android.ProductShot(Modifier.fillMaxSize().padding(bottom = 14.dp))

            // Lens reflection: the very frame the lens is drawing, small and faint, sitting on
            // the right lens and tilted like a highlight. Hidden when idle so it never lies.
            if (preview != null && pose == GlassesPose.Connected) {
                val w = maxWidth * 0.26f
                Image(
                    bitmap = preview.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .offset(x = maxWidth * 0.555f, y = maxHeight * 0.245f)
                        .width(w)
                        .aspectRatio(540f / 220f)
                        .clip(RoundedCornerShape(3.dp))
                        .rotate(-6f)
                        .alpha(0.30f),
                )
            }

            }

        // Explicit connect button. The whole hero is tappable, but a hidden tap target is not an
        // affordance — nobody finds it. This is the control people actually look for.
        Box(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 6.dp)) {
            when (pose) {
                GlassesPose.Connected -> OutlinedButton(
                    onClick = onDisconnect,
                    modifier = Modifier.fillMaxWidth().height(50.dp),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, LensColors.Border),
                ) {
                    Text("断开连接", color = LensColors.TextMuted, fontSize = 15.sp)
                }

                GlassesPose.Connecting -> Button(
                    onClick = {},
                    enabled = false,
                    modifier = Modifier.fillMaxWidth().height(50.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        disabledContainerColor = LensColors.SurfaceAlt,
                        disabledContentColor = LensColors.TextMuted,
                    ),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = LensColors.Accent,
                    )
                    Spacer(Modifier.width(10.dp))
                    Text("正在连接…", fontSize = 15.sp)
                }

                GlassesPose.Resting -> Button(
                    onClick = onConnect,
                    modifier = Modifier.fillMaxWidth().height(50.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = LensColors.Accent,
                        contentColor = LensColors.Base,
                    ),
                ) {
                    Icon(Icons.Outlined.BluetoothSearching, null, Modifier.size(19.dp), tint = LensColors.Base)
                    Spacer(Modifier.width(10.dp))
                    Text("连接眼镜", color = LensColors.Base, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }

        // Hint sits on the page background, never on the product shot.
        Text(
            when (pose) {
                GlassesPose.Connected -> "长按产品图可开关镜屏"
                GlassesPose.Connecting -> "正在建立连接…"
                GlassesPose.Resting -> "请确认眼镜已开机，并与手机保持在范围内"
            },
            style = MaterialTheme.typography.labelMedium,
            color = LensColors.TextFaint,
            modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )

        // Why the last connect attempt failed. Without this the button looks dead: the exception is
        // swallowed by AppModel.attempt and nothing on screen changes.
        if (!error.isNullOrBlank()) {
            Box(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 8.dp)) {
                Text(
                    error,
                    style = MaterialTheme.typography.bodySmall,
                    color = LensColors.Danger,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(LensColors.Danger.copy(alpha = 0.10f))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                )
            }
        }

        // Devices the last scan found. Without this the scan runs for 12 s and then ends silently,
        // leaving the user with no way to pick the glasses.
        if (!connected && devices.isNotEmpty()) {
            Box(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 8.dp)) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(LensColors.Surface)
                        .border(1.dp, LensColors.Border, RoundedCornerShape(12.dp))
                        .padding(vertical = 4.dp),
                ) {
                    Text(
                        "找到 ${devices.size} 台眼镜，点一台连接",
                        style = MaterialTheme.typography.labelMedium,
                        color = LensColors.TextMuted,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    )
                    devices.forEach { device ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .combinedClickable(
                                    onClick = { onPickDevice(device, false) },
                                    onLongClick = { onPickDevice(device, true) },
                                )
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                Icons.Outlined.Bluetooth,
                                contentDescription = null,
                                tint = LensColors.Accent,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(device.name, style = MaterialTheme.typography.bodyMedium, color = LensColors.Text)
                                Text(
                                    device.bluetooth.address,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = LensColors.TextFaint,
                                )
                            }
                            Text("连接", style = MaterialTheme.typography.labelMedium, color = LensColors.Accent)
                        }
                    }
                }
            }
        }

        // 3: what the lens actually draws, 1:1.
        LensCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("镜屏", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.width(8.dp))
                Text("540 × 220", style = MaterialTheme.typography.labelSmall, color = LensColors.TextFaint)
                Spacer(Modifier.weight(1f))
                Text(
                    when {
                        !connected -> "未连接"
                        !mirrorActive -> "未开启"
                        else -> "实时"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = if (connected && mirrorActive) LensColors.Accent else LensColors.TextMuted,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    if (mirrorActive) "关闭镜屏" else "开启镜屏",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (connected) LensColors.Accent else LensColors.TextFaint,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (connected) LensColors.Accent.copy(alpha = 0.12f) else LensColors.Surface)
                        .clickable(enabled = connected, onClick = onToggleMirror)
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                )
            }
            Spacer(Modifier.height(10.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(540f / 220f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color.Black)
                    .border(1.dp, LensColors.Border, RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center,
            ) {
                val frame = preview
                if (frame != null) {
                    Image(
                        bitmap = frame.asImageBitmap(),
                        contentDescription = "眼镜正在显示的镜屏画面",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Text(
                        if (mirrorActive) "等待第一帧…" else "开启镜屏后这里显示 1:1 画面",
                        style = MaterialTheme.typography.bodySmall,
                        color = LensColors.TextFaint,
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            Text(displayText, style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted)
        }

        // 4: the two feature switches.
        LensCard {
            FeatureSwitch(
                icon = Icons.Outlined.MusicNote,
                title = "歌词",
                sub = "两行：当前句 + 下一句",
                checked = lyricsOn,
                enabled = mirrorActive,
                onChange = { onSetFeatures(it, navOn) },
            )
            HorizontalDivider(color = LensColors.Border, modifier = Modifier.padding(vertical = 4.dp))
            FeatureSwitch(
                icon = Icons.Outlined.Navigation,
                title = "导航",
                sub = "箭头 + 距离 + 路名，路口才亮",
                checked = navOn,
                enabled = mirrorActive,
                onChange = { onSetFeatures(lyricsOn, it) },
            )
        }

        // Facts.
        LensCard {
            StatRow(Icons.Outlined.Bluetooth, "链路", linkText, connected)
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 6.dp)) {
                Icon(
                    Icons.Outlined.Monitor,
                    null,
                    tint = if (mirrorActive) LensColors.Accent else LensColors.TextFaint,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("常驻镜屏", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    Text(
                        when {
                            !connected -> "连接眼镜后可开启"
                            !mirrorActive -> "未开启"
                            lyricsOn && navOn -> "歌词 + 导航"
                            lyricsOn -> "仅歌词"
                            navOn -> "仅导航"
                            else -> "已开启，两个源都关"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = LensColors.TextFaint,
                    )
                }
                Switch(
                    checked = mirrorActive,
                    onCheckedChange = { onToggleMirror() },
                    enabled = connected,
                )
            }
        }

        Spacer(Modifier.height(28.dp))
    }
}

@Composable
private fun FeatureSwitch(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    sub: String,
    checked: Boolean,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 6.dp)) {
        Icon(icon, null, tint = if (enabled) LensColors.Accent else LensColors.TextFaint, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(sub, style = MaterialTheme.typography.labelSmall, color = LensColors.TextFaint)
        }
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            enabled = enabled,
            colors = SwitchDefaults.colors(
                checkedThumbColor = LensColors.Base,
                checkedTrackColor = LensColors.Accent,
                uncheckedThumbColor = LensColors.TextMuted,
                uncheckedTrackColor = LensColors.SurfaceAlt,
            ),
        )
    }
}