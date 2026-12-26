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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private class Category(val labelRes: Int, val type: FileType, val screen: Screen)

private val categories = listOf(
    Category(R.string.category_images, FileType.IMAGE, Screen.IMAGES),
    Category(R.string.category_videos, FileType.VIDEO, Screen.VIDEOS),
    Category(R.string.category_audio, FileType.AUDIO, Screen.AUDIO),
    Category(R.string.category_documents, FileType.DOCUMENT, Screen.DOCUMENTS),
    Category(R.string.category_downloads, FileType.UNKNOWN, Screen.DOWNLOADS),
    Category(R.string.category_apks, FileType.APK, Screen.APKS),
)

/** Used and total bytes. */
private data class Storage(val used: Long, val total: Long)

@Composable
fun HomeScreen(
    refresh: Int,
    hasAccess: Boolean = true,
    onRequestAccess: () -> Unit = {},
    onSearch: () -> Unit,
    onOpen: (Screen) -> Unit,
    onOpenPath: (String) -> Unit = {},
) {
    val storage by produceState<Storage?>(null, refresh, FileOps.revision) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val stat = StatFs(Environment.getExternalStorageDirectory().path)
                Storage(stat.totalBytes - stat.availableBytes, stat.totalBytes)
            }.getOrNull()
        }
    }
    val context = LocalContext.current
    var mountTick by remember { mutableIntStateOf(0) }
    ObserveStorageChanges { mountTick++ }
    val removables by produceState(emptyList<RemovableVolume>(), refresh, mountTick, FileOps.revision) {
        value = withContext(Dispatchers.IO) { runCatching { listRemovableVolumes(context) }.getOrDefault(emptyList()) }
    }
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
                        stringResource(R.string.home_title),
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.headlineLarge,
                    )
                    ToolbarButton(R.drawable.ic_search, stringResource(R.string.action_search), onSearch)
                    ToolbarButton(R.drawable.ic_settings, stringResource(R.string.action_settings)) {
                        onOpen(Screen.SETTINGS)
                    }
                }
                Spacer(Modifier.height(16.dp))

                if (!hasAccess) {
                    Surface(
                        onClick = onRequestAccess,
                        shape = shape,
                        color = colors.secondaryContainer,
                        modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                    ) {
                        Text(
                            stringResource(R.string.permission_limited_banner),
                            Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSecondaryContainer,
                        )
                    }
                }
                Heading(stringResource(R.string.home_categories))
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
                                    stringResource(category.labelRes),
                                    style = MaterialTheme.typography.labelMedium,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))
                Heading(stringResource(R.string.home_storage))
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
                        Text(
                            stringResource(R.string.internal_storage),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    StorageBar(storage)
                    val space = storage
                    if (space != null) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            stringResource(
                                R.string.storage_used_of,
                                gigabytes(space.used),
                                gigabytes(space.total),
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }

                removables.forEach { vol ->
                    Spacer(Modifier.height(8.dp))
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(shape)
                            .background(cardColor)
                            .clickable { onOpenPath(vol.path) }
                            .padding(16.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                painterResource(R.drawable.ic_folder),
                                contentDescription = null,
                                tint = colors.primary,
                            )
                            Spacer(Modifier.width(12.dp))
                            Text(
                                if (vol.readOnly) "${vol.label} (${stringResource(R.string.removable_read_only)})" else vol.label,
                                style = MaterialTheme.typography.bodyLarge,
                            )
                        }
                        if (vol.totalBytes > 0L) {
                            Spacer(Modifier.height(12.dp))
                            StorageBar(Storage(vol.usedBytes, vol.totalBytes))
                            Spacer(Modifier.height(8.dp))
                            Text(
                                stringResource(
                                    R.string.storage_used_of,
                                    gigabytes(vol.usedBytes),
                                    gigabytes(vol.totalBytes),
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                            )
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))
                HomeRow(R.drawable.ic_recent, stringResource(R.string.category_recent), shape) {
                    onOpen(Screen.RECENT)
                }
                HomeRow(R.drawable.ic_action_delete, stringResource(R.string.category_trash), shape) {
                    onOpen(Screen.TRASH)
                }
                Spacer(Modifier.weight(1f))
                if (version != null) {
                    Text(
                        stringResource(R.string.version_label, version),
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
    return String.format(Locale.ENGLISH, if (value < 10) "%.1f GB" else "%.0f GB", value)
}
