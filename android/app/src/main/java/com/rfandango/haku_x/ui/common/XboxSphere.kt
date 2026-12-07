package com.rfandango.haku_x.ui.common

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The bluish tone of the reference sidebar / bottom navigation: dark blue
 * translucent, with a blue glow on its edge. Used by the home navigation
 * (sidebar in landscape, bottom bar in portrait) and by the settings
 * category column.
 */
val BluishNavBackground = Color(0xE60D1B33)
val BluishNavBorder = Color(0xFF2E5AAC)
val BluishNavGlow = Color(0xFF3D7BFF)
val BluishNavSelectedBackground = Color(0x332E5AAC)

/** Xbox green accent used by the redesign (logo, Jogar button, selection). */
val HakuXGreen = Color(0xFF52B043)
val HakuXNeon = Color(0xFF9BF00B)

/**
 * The glowing green X sphere from the HakuX identity: a silver ball with a
 * green X, drawn with Canvas so no raster asset is needed. The X is two
 * rounded bars rotated ±45° over a metallic radial gradient, with a green
 * outer glow.
 */
@Composable
fun XboxSphere(modifier: Modifier = Modifier, size: Dp = 36.dp) {
  Canvas(modifier = modifier.size(size)) {
    val radius = size.toPx() / 2f
    val center = Offset(size.toPx() / 2f, size.toPx() / 2f)
    // Green outer glow.
    drawCircle(
      brush = Brush.radialGradient(
        colors = listOf(Color(0x8052B043), Color.Transparent),
        center = center,
        radius = radius * 1.15f,
      ),
      center = center,
      radius = radius * 1.15f,
    )
    // Silver ball.
    drawCircle(
      brush = Brush.radialGradient(
        colors = listOf(
          Color(0xFFF4F6F4),
          Color(0xFFC9D2C9),
          Color(0xFF8A968A),
          Color(0xFF5A665A),
        ),
        center = Offset(center.x - radius * 0.35f, center.y - radius * 0.4f),
        radius = radius * 1.25f,
      ),
      center = center,
      radius = radius * 0.92f,
    )
    // Green X: two rounded bars rotated ±45°.
    val barWidth = radius * 0.34f
    val barLength = radius * 1.28f
    val barColor = Brush.linearGradient(
      colors = listOf(Color(0xFF7ED957), Color(0xFF2E7D32), Color(0xFF1B5E20)),
      start = Offset(center.x - barLength / 2f, center.y - barLength / 2f),
      end = Offset(center.x + barLength / 2f, center.y + barLength / 2f),
    )
    rotate(degrees = 45f, pivot = center) {
      drawRoundRect(
        brush = barColor,
        topLeft = Offset(center.x - barWidth / 2f, center.y - barLength / 2f),
        size = androidx.compose.ui.geometry.Size(barWidth, barLength),
        cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f),
      )
    }
    rotate(degrees = -45f, pivot = center) {
      drawRoundRect(
        brush = barColor,
        topLeft = Offset(center.x - barWidth / 2f, center.y - barLength / 2f),
        size = androidx.compose.ui.geometry.Size(barWidth, barLength),
        cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f),
      )
    }
    // Thin rim.
    drawCircle(
      color = Color(0xFF2E7D32),
      center = center,
      radius = radius * 0.92f,
      style = Stroke(width = radius * 0.05f),
    )
    // Highlight dot, top-left.
    drawCircle(
      color = Color.White.copy(alpha = 0.55f),
      center = Offset(center.x - radius * 0.42f, center.y - radius * 0.48f),
      radius = radius * 0.18f,
    )
  }
}

/** Radial green glow (the Earth's glow behind the hero) for a Box background. */
fun earthGlowBrush(): Brush = Brush.radialGradient(
  colors = listOf(
    Color(0x3352B043),
    Color(0x112E5AAC),
    Color.Transparent,
  ),
  radius = 900f,
)
