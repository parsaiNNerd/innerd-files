package io.github.parsainnerd.filemanager

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DecimalStyle
import java.util.Locale

private val englishDayFormat = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)
private val persianDayFormat = DateTimeFormatter
    .ofPattern("d MMMM yyyy", Locale.forLanguageTag("fa"))
    .withDecimalStyle(DecimalStyle.STANDARD)

/**
 * Formats a Unix timestamp in the phone's time zone using Gregorian dates
 * with Western digits (0-9) and localized month names.
 */
fun formatDate(unixSeconds: Long, context: Context? = null): String {
    val persian = context?.let { isPersianLocale(resolveLocale(it, Prefs.language)) }
        ?: (Prefs.language == AppLanguage.PERSIAN)
    val format = if (persian) persianDayFormat else englishDayFormat
    return format.format(Instant.ofEpochSecond(unixSeconds).atZone(ZoneId.systemDefault()))
}

/**
 * Applies the selected app language and layout direction (RTL for Persian,
 * LTR otherwise) live to all Compose content inside.
 */
@Composable
fun ProvideAppLocale(content: @Composable () -> Unit) {
    val base = LocalContext.current
    val language = Prefs.language
    val locale = remember(base, language) { resolveLocale(base, language) }
    val config = remember(base, language) { localizedConfiguration(base, language) }
    val wrapped = remember(base, language) { base.createConfigurationContext(config) }
    val direction = if (isPersianLocale(locale)) LayoutDirection.Rtl else LayoutDirection.Ltr
    CompositionLocalProvider(
        LocalContext provides wrapped,
        LocalConfiguration provides config,
        LocalLayoutDirection provides direction,
        content = content,
    )
}

/**
 * For every screen's bottom bar slot. It always keeps the height of the
 * navigation buttons (or keyboard), also with nothing in it, so the Scaffold's
 * bottom padding is never too small for the last list item.
 */
@Composable
fun BottomBars(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .windowInsetsPadding(
                WindowInsets.safeDrawing.only(
                    WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom,
                ),
            ),
        content = content,
    )
}

/** A rounded bar that floats above the list. */
@Composable
fun FloatingBar(content: @Composable () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        shape = RoundedCornerShape(32.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        // The outline keeps it visible on black, where a shadow does not show.
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shadowElevation = 8.dp,
        content = content,
    )
}

/**
 * The Scaffold padding without its bottom. Lists take the bottom as content
 * padding instead, so they scroll behind the floating bar.
 */
@Composable
fun PaddingValues.exceptBottom(): PaddingValues {
    val direction = LocalLayoutDirection.current
    return PaddingValues(
        start = calculateStartPadding(direction),
        top = calculateTopPadding(),
        end = calculateEndPadding(direction),
    )
}

@Composable
fun ToolbarButton(icon: Int, description: String, onClick: () -> Unit) {
    IconButton(onClick = onClick) {
        Icon(painterResource(icon), contentDescription = description)
    }
}

/** Back arrow that automatically mirrors in RTL layouts. */
@Composable
fun BackButton(onClick: () -> Unit) {
    IconButton(onClick = onClick) {
        Icon(
            painterResource(R.drawable.ic_back),
            contentDescription = stringResource(R.string.action_back),
        )
    }
}
