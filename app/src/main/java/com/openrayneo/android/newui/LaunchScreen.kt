package com.openrayneo.android.newui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openrayneo.android.R

/**
 * In-app launch screen. Deliberately static: the system splash window shows the same mark at the
 * same on-screen size, so this has to land pixel-identical, not animate in. The fade to the real UI
 * is driven by the caller.
 *
 * The 268dp image box looks oversized, but the vector only fills 55% of its 108 unit viewport, so
 * the drawn ring is ~147dp — the same size the system splash draws it.
 */
@Composable
internal fun LaunchScreen() {
    Box(Modifier.fillMaxSize().background(LensColors.Base), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier.offset(y = (-44).dp),
        ) {
            Image(
                painter = painterResource(R.drawable.ic_wave_mark),
                contentDescription = null,
                modifier = Modifier.size(268.dp),
            )
            Spacer(Modifier.height(10.dp))
            Text(
                "Moss",
                color = LensColors.Text,
                fontSize = 24.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 3.sp,
            )
            Spacer(Modifier.height(9.dp))
            Text(
                "旁听助手",
                color = LensColors.Accent.copy(alpha = 0.62f),
                fontSize = 12.sp,
                letterSpacing = 2.sp,
            )
        }

        Box(
            Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 92.dp)
                .size(width = 28.dp, height = 2.dp)
                .background(LensColors.Accent.copy(alpha = 0.5f), RoundedCornerShape(1.dp)),
        )
    }
}