package com.tailconnector.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/**
 * Fixed semantic colours for health indicators. Deliberately independent of the
 * colour scheme (which may be wallpaper-derived) so "ready / degraded / down"
 * reads the same on every device.
 */
@Immutable
class StatusColors(
    val ok: Color,
    val warn: Color,
    val bad: Color,
    val idle: Color
)

internal val LightStatusColors = StatusColors(
    ok = Color(0xFF188038),
    warn = Color(0xFF9A6C00),
    bad = Color(0xFFBA1A1A),
    idle = Color(0xFF777680)
)

internal val DarkStatusColors = StatusColors(
    ok = Color(0xFF5BB974),
    warn = Color(0xFFF5BD4F),
    bad = Color(0xFFFFB4AB),
    idle = Color(0xFF91909A)
)

val LocalStatusColors = staticCompositionLocalOf { LightStatusColors }

val MaterialTheme.statusColors: StatusColors
    @Composable
    @ReadOnlyComposable
    get() = LocalStatusColors.current
