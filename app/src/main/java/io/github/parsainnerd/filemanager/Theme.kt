package io.github.parsainnerd.filemanager

import android.os.Build
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

/**
 * Material 3 colors, from the wallpaper on Android 12+. Dark uses a black
 * background with neutral greys for cards, menus and dialogs.
 */
@Composable
fun appColors(dark: Boolean): ColorScheme {
    val context = LocalContext.current
    val dynamic = Build.VERSION.SDK_INT >= 31
    if (!dark) return if (dynamic) dynamicLightColorScheme(context) else lightColorScheme()
    val base = if (dynamic) dynamicDarkColorScheme(context) else darkColorScheme()
    return base.copy(
        background = Color.Black,
        onBackground = Color(0xFFECECEC),
        surface = Color.Black,
        onSurface = Color(0xFFECECEC),
        surfaceDim = Color.Black,
        surfaceContainerLowest = Color.Black,
        surfaceContainerLow = Color(0xFF0E0E0E),
        surfaceContainer = Color(0xFF151515),
        surfaceContainerHigh = Color(0xFF1C1C1C),
        surfaceContainerHighest = Color(0xFF262626),
    )
}
