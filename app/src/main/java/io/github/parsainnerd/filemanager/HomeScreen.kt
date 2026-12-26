package io.github.parsainnerd.filemanager

import android.os.Environment
import android.os.StatFs
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private class Category(val label: String, val type: FileType, val screen: Screen)

private val categories = listOf(
    Category("Images", FileType.IMAGE, Screen.IMAGES),
    Category("Videos", FileType.VIDEO, Screen.VIDEOS),
    Category("Audio files", FileType.AUDIO, Screen.AUDIO),
    Category("Documents", FileType.DOCUMENT, Screen.DOCUMENTS),
    Category("Downloads", FileType.UNKNOWN, Screen.DOWNLOADS),
    Category("Installation files", FileType.APK, Screen.APKS),
)

/** Used and total bytes. */
private data class Storage(val used: Long, val total: Long)

@Composable
fun HomeScreen(refresh: Int, onSearch: () -> Unit, onOpen: (Screen) -> Unit) {
    val storage by produceState<Storage?>(null, refresh, FileOps.revision) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val stat = StatFs(Environment.getExternalStorageDirectory().path)
                Storage(stat.totalBytes - stat.availableBytes, stat.totalBytes)
            }.getOrNull()
        }
    }
    val context = LocalContext.current
    val version = remember {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }
            .getOrNull()
    }
    val colors = MaterialTheme.colorScheme
    val dark = isDarkTheme()
    val page = if (dark) colors.surface else colors.surfaceContainer
    val cardColor = if (dark) colors.surfaceContainerHigh else colors.surfaceContainerLowest
    val shape = RoundedCornerShape(20.dp)

    Scaffold(
        containerColor = page,
        contentWindowInsets = WindowInsets.safeDrawing,
        bottomBar = { BottomBars { PasteBar(null) } },
    ) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding.exceptBottom())) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    // At least a full screen, so the version can sit at its bottom.
                    .heightIn(min = maxHeight)
                    .padding(horizontal = 16.dp)
                    .padding(top = 16.dp, bottom = padding.calculateBottomPadding() + 8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "My Files",
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.headlineLarge,
                    )
                    ToolbarButton(R.drawable.ic_search, "Search", onSearch)
                    ToolbarButton(R.drawable.ic_settings, "Settings") { onOpen(Screen.SETTINGS) }
                }
                Spacer(Modifier.height(16.dp))

                Heading("Categories")
                categories.chunked(3).forEach { row ->
                    Row(
                        Modifier.fillMaxWidth().height(IntrinsicSize.Max).padding(bottom = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        row.forEach { category ->
                            Column(
                                Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .clip(shape)
                                    .background(cardColor)
                                    .clickable { onOpen(category.screen) }
                                    .padding(horizontal = 4.dp, vertical = 10.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                CategoryIcon(category)
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    category.label,
                                    style = MaterialTheme.typography.labelMedium,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))
                Heading("Storage")
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(shape)
                        .background(cardColor)
                        .clickable { onOpen(Screen.STORAGE) }
                        .padding(16.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            painterResource(R.drawable.ic_phone),
                            contentDescription = null,
                            tint = colors.primary,
                        )
                        Spacer(Modifier.width(12.dp))
                        Text("Internal storage", style = MaterialTheme.typography.bodyLarge)
                    }
                    Spacer(Modifier.height(12.dp))
                    StorageBar(storage)
                    val space = storage
                    if (space != null) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "${gigabytes(space.used)} used of ${gigabytes(space.total)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))
                HomeRow(R.drawable.ic_recent, "Recent files", shape) { onOpen(Screen.RECENT) }
                HomeRow(R.drawable.ic_action_delete, "Trash", shape) { onOpen(Screen.TRASH) }
                Spacer(Modifier.weight(1f))
                if (version != null) {
                    Text(
                        "Version $version",
                        Modifier.fillMaxWidth().padding(top = 16.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

@Composable
private fun CategoryIcon(category: Category) {
    val dark = isDarkTheme()
    // Downloads is not a file type: it has its own icon in the app's blue.
    val downloads = category.screen == Screen.DOWNLOADS
    val color = if (downloads) FileType.DOCUMENT.color(dark) else category.type.color(dark)
    Box(
        Modifier
            .size(36.dp)
            .background(color.copy(alpha = if (dark) 0.2f else 0.13f), RoundedCornerShape(12.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painterResource(if (downloads) R.drawable.ic_download else category.type.icon),
            contentDescription = null,
            modifier = Modifier.size(22.dp),
            tint = color,
        )
    }
}

@Composable
private fun HomeRow(icon: Int, label: String, shape: Shape, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painterResource(icon),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.width(16.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun Heading(text: String) {
    Text(
        text,
        Modifier.padding(bottom = 8.dp),
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.Bold,
    )
}

@Composable
private fun StorageBar(storage: Storage?) {
    val fraction =
        if (storage == null || storage.total <= 0) 0f
        else (storage.used.toFloat() / storage.total).coerceIn(0f, 1f)
    Box(
        Modifier
            .fillMaxWidth()
            .height(12.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
    ) {
        Box(
            Modifier
                .fillMaxHeight()
                .fillMaxWidth(fraction)
                .background(MaterialTheme.colorScheme.primary),
        )
    }
}

private fun gigabytes(bytes: Long): String {
    val value = bytes / (1024.0 * 1024.0 * 1024.0)
    return String.format(Locale.getDefault(), if (value < 10) "%.1f GB" else "%.0f GB", value)
}
