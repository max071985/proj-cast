package com.projcast.phone.ui

import android.os.Build
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

private val FallbackDarkColors = darkColorScheme(
    primary = Color(0xFFA970FF),
    onPrimary = Color(0xFF1A003D),
    primaryContainer = Color(0xFF4F2499),
    onPrimaryContainer = Color(0xFFEDE0FF),
    secondary = Color(0xFF7DD3FC),
    onSecondary = Color(0xFF002B3D),
    secondaryContainer = Color(0xFF1E293B),
    onSecondaryContainer = Color(0xFFE2E8F0),
    background = Color(0xFF0B0E14),
    onBackground = Color(0xFFE6EDF3),
    surface = Color(0xFF0B0E14),
    onSurface = Color(0xFFE6EDF3),
    surfaceVariant = Color(0xFF151A24),
    onSurfaceVariant = Color(0xFF94A3B8),
    surfaceContainerLow = Color(0xFF111620),
    surfaceContainer = Color(0xFF151A24),
    surfaceContainerHigh = Color(0xFF1D2432),
    outline = Color(0xFF283244),
    error = Color(0xFFF87171),
    onError = Color(0xFF3B0909)
)

@Composable
fun ProjCastPhoneTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val colorScheme = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        dynamicDarkColorScheme(context)
    } else {
        FallbackDarkColors
    }

    MaterialTheme(
        colorScheme = colorScheme,
        content = content
    )
}
