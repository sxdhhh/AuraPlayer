// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Text

/** 过渡期间只显示状态文案，避免把混音状态扩散到封面、标题和进度条视觉层。 */
@Composable
internal fun AuraMixBadge(
    accent: Color,
    modifier: Modifier = Modifier,
) {
    Text(
        text = "automix",
        color = accent,
        fontSize = 11.sp,
        lineHeight = 13.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = modifier,
    )
}
