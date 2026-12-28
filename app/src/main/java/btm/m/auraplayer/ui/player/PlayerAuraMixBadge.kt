// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui.player

import android.graphics.BlurMaskFilter
import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Text

/**
 * 混音期间替换音质徽章的 "automix" 徽章：等功率交叉淡化进行时，在胶囊内部用辉光条
 * 展示 mix 进度（0 → 1），辉光跟随进度前端移动。
 */
@Composable
internal fun AuraMixBadge(
    progress: Float,
    accent: Color,
    isDark: Boolean,
    modifier: Modifier = Modifier,
) {
    val p = progress.coerceIn(0f, 1f)
    val shape = RoundedCornerShape(50)
    val glowAlpha = if (isDark) .34f else .26f
    Box(
        modifier
            .clip(shape)
            .background(accent.copy(alpha = if (isDark) .20f else .14f))
            .padding(horizontal = 11.dp, vertical = 2.dp),
    ) {
        // 辉光进度：底轨 + 进度条 + 前端光晕
        Canvas(Modifier.matchParentSize()) {
            val h = size.height
            val w = size.width
            val barH = 2.2.dp.toPx().coerceAtLeast(1.5f)
            val y = h - barH * 1.6f
            val trackColor = accent.copy(alpha = glowAlpha * .35f)
            drawRoundRect(
                color = trackColor,
                topLeft = Offset(2.dp.toPx(), y),
                size = Size((w - 4.dp.toPx()).coerceAtLeast(0f), barH),
                cornerRadius = CornerRadius(barH / 2f, barH / 2f),
            )
            val filled = ((w - 4.dp.toPx()) * p).coerceAtLeast(0f)
            if (filled > 0f) {
                drawRoundRect(
                    color = accent.copy(alpha = .95f),
                    topLeft = Offset(2.dp.toPx(), y),
                    size = Size(filled, barH),
                    cornerRadius = CornerRadius(barH / 2f, barH / 2f),
                )
            }
            // 前端光晕（BlurMaskFilter 走原生 canvas）
            if (p > 0f) {
                val headX = 2.dp.toPx() + filled
                drawIntoCanvas { canvas ->
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = accent.copy(alpha = .85f).toArgb()
                        maskFilter = BlurMaskFilter(barH * 3.2f, BlurMaskFilter.Blur.NORMAL)
                    }
                    canvas.nativeCanvas.drawCircle(headX, y + barH / 2f, barH * 1.9f, paint)
                }
            }
            // 胶囊边缘的整体辉光
            drawIntoCanvas { canvas ->
                val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = accent.copy(alpha = (.55f * (.35f + .65f * p))).toArgb()
                    maskFilter = BlurMaskFilter(6f, BlurMaskFilter.Blur.NORMAL)
                }
                canvas.nativeCanvas.drawRoundRect(
                    0f, 0f, w, h, h / 2f, h / 2f, edge,
                )
            }
            drawRect(
                brush = Brush.verticalGradient(
                    listOf(
                        Color.White.copy(alpha = .10f * p),
                        Color.Transparent,
                    ),
                ),
                size = size,
            )
        }
        Text(
            text = "automix",
            color = accent,
            fontSize = 11.sp,
            lineHeight = 13.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(bottom = 1.5.dp),
        )
    }
}