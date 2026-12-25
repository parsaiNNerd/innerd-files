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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private class Category(val label: String, val icon: String, val screen: Screen)

private val categories = listOf(
    Category("Images", "🖼️", Screen.IMAGES),
    Category("Videos", "🎬", Screen.VIDEOS),
    Category("Audio files", "🎵", Screen.AUDIO),
    Category("Documents", "📄", Screen.DOCUMENTS),
    Category("Downloads", "📥", Screen.DOWNLOADS),
    Category("Installation files", "APK", Screen.APKS),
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
    val dark = colors.background.luminance() < 0.5f
    val page = if (dark) colors.surface else colors.surfaceContainer
    val cardColor = if (dark) colors.surfaceContainerHigh else colors.surfaceContainerLowest
    val shape = RoundedCornerShape(24.dp)

    Scaffold(containerColor = page, bottomBar = { PasteBar(null) }) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 24.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "My Files",
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.headlineLarge,
                )
                IconButton(onClick = onSearch) { Text("🔍", fontSize = 22.sp) }
            }
            Spacer(Modifier.height(24.dp))
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .clickable { onOpen(Screen.RECENT) }
                    .padding(horizontal = 8.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("🕒", fontSize = 22.sp)
                Spacer(Modifier.width(20.dp))
                Text("Recent files", style = MaterialTheme.typography.bodyLarge)
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .clickable { onOpen(Screen.TRASH) }
                    .padding(horizontal = 8.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("🗑️", fontSize = 22.sp)
                Spacer(Modifier.width(20.dp))
                Text("Trash", style = MaterialTheme.typography.bodyLarge)
            }
            HorizontalDivider(Modifier.padding(vertical = 12.dp))

            Heading("Categories")
            categories.chunked(3).forEach { row ->
                Row(
                    Modifier.fillMaxWidth().height(IntrinsicSize.Max).padding(bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    row.forEach { category ->
                        Column(
                            Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .clip(shape)
                                .background(cardColor)
                                .clickable { onOpen(category.screen) }
                                .padding(horizontal = 6.dp, vertical = 16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Box(Modifier.height(40.dp), contentAlignment = Alignment.Center) {
                                if (category.screen == Screen.APKS) {
                                    Text(
                                        category.icon,
                                        color = if (dark) Color(0xFF9CCC65) else Color(0xFF558B2F),
                                        fontSize = 20.sp,
                                        fontWeight = FontWeight.Bold,
                                    )
                                } else {
                                    Text(category.icon, fontSize = 28.sp)
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                            Text(
                                category.label,
                                style = MaterialTheme.typography.bodyMedium,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(8.dp))
            Heading("Storage")
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .clickable { onOpen(Screen.STORAGE) }
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("📱", Modifier.padding(horizontal = 8.dp), fontSize = 22.sp)
                Spacer(Modifier.width(8.dp))
                StorageBar(storage, Modifier.weight(1f))
            }
            ThemeRow(Modifier.align(Alignment.CenterHorizontally).padding(top = 16.dp))
            if (version != null) {
                Text(
                    "Version $version",
                    Modifier.fillMaxWidth(),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun ThemeRow(modifier: Modifier) {
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        TextButton(onClick = { open = true }) { Text("Theme: ${Prefs.theme.label}") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            ThemeMode.values().forEach { mode ->
                DropdownMenuItem(
                    text = { Text((if (mode == Prefs.theme) "✓ " else "    ") + mode.label) },
                    onClick = {
                        open = false
                        Prefs.chooseTheme(mode)
                    },
                )
            }
        }
    }
}

@Composable
private fun Heading(text: String) {
    Text(
        text,
        Modifier.padding(top = 4.dp, bottom = 12.dp),
        style = MaterialTheme.typography.titleLarge,
        fontWeight = FontWeight.Bold,
    )
}

@Composable
private fun StorageBar(storage: Storage?, modifier: Modifier) {
    val fraction =
        if (storage == null || storage.total <= 0) 0f
        else (storage.used.toFloat() / storage.total).coerceIn(0f, 1f)
    Box(
        modifier
            .height(48.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .align(Alignment.CenterStart)
                .fillMaxHeight()
                .fillMaxWidth(fraction)
                .background(MaterialTheme.colorScheme.primaryContainer),
        )
        Text(
            if (storage == null) "Internal storage"
            else "${gigabytes(storage.used)} / ${gigabytes(storage.total)}",
            color = MaterialTheme.colorScheme.onSurface,
            fontWeight = FontWeight.Medium,
        )
    }
}

private fun gigabytes(bytes: Long): String {
    val value = bytes / (1024.0 * 1024.0 * 1024.0)
    return String.format(Locale.getDefault(), if (value < 10) "%.1f GB" else "%.0f GB", value)
}
