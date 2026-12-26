package io.github.parsainnerd.filemanager

import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.parsainnerd.filemanager.core.SortKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val PROJECT = "github.com/parsaiNNerd/innerd-files"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val version = remember {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }
            .getOrNull()
    }
    val sort = Prefs.sort
    // What a first change starts from.
    val base = sort ?: BY_NAME

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        bottomBar = { BottomBars {} },
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = { TextButton(onClick = onBack) { Text("Back") } },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding.exceptBottom())
                .verticalScroll(rememberScrollState())
                .padding(bottom = padding.calculateBottomPadding()),
        ) {
            Section("Theme")
            ThemeMode.values().forEach { mode ->
                Choice(mode.label, mode == Prefs.theme) { Prefs.chooseTheme(mode) }
            }

            HorizontalDivider()
            Section("Files")
            Toggle("Show hidden files", Prefs.showHidden) { Prefs.toggleHidden() }

            HorizontalDivider()
            Section("Default sort")
            if (sort == null) {
                Note(
                    "Nothing chosen yet: folders and search sort by name; " +
                        "Recent, categories and trash show the newest first.",
                )
            }
            listOf(
                SortKey.NAME to "Name",
                SortKey.DATE to "Date",
                SortKey.SIZE to "Size",
                SortKey.TYPE to "Type",
            ).forEach { (key, label) ->
                Choice(label, sort?.key == key) { Prefs.choose(base.copy(key = key)) }
            }
            Spacer(Modifier.height(8.dp))
            Choice("Ascending", sort?.ascending == true) {
                Prefs.choose(base.copy(ascending = true))
            }
            Choice("Descending", sort?.ascending == false) {
                Prefs.choose(base.copy(ascending = false))
            }
            Toggle("Folders first", base.foldersFirst) { on ->
                Prefs.choose(base.copy(foldersFirst = on))
            }

            HorizontalDivider()
            Section("Empty trash automatically")
            Note("Checked when the app starts. Older items are deleted forever.")
            listOf(0 to "Never", 7 to "After 7 days", 30 to "After 30 days")
                .forEach { (days, label) ->
                    Choice(label, days == Prefs.trashDays) { Prefs.chooseTrashDays(days) }
                }

            HorizontalDivider()
            Section("Storage")
            ThumbnailCacheRow()

            HorizontalDivider()
            Section("About")
            Info("App name", "Files")
            Info("Version", version ?: "Unknown")
            Info("Package name", context.packageName)
            Info("Built with", "Rust backend + Jetpack Compose")
            ListItem(
                headlineContent = { Text("Source code") },
                supportingContent = {
                    Text(PROJECT, color = MaterialTheme.colorScheme.primary)
                },
                modifier = Modifier.clickable {
                    try {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse("https://$PROJECT")),
                        )
                    } catch (e: Exception) {
                        FileOps.error = "No browser can open this link"
                    }
                },
            )
        }
    }
}

@Composable
private fun ThumbnailCacheRow() {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var cleared by remember { mutableStateOf(0) }
    val size by produceState<Long?>(null, cleared) {
        value = withContext(Dispatchers.IO) { ThumbnailDisk.size(context) }
    }
    ListItem(
        headlineContent = { Text("Thumbnail cache") },
        supportingContent = {
            Text(size?.let { Formatter.formatShortFileSize(context, it) } ?: "Counting…")
        },
        trailingContent = {
            TextButton(
                onClick = {
                    scope.launch {
                        withContext(Dispatchers.IO) { clearThumbnails(context) }
                        cleared++
                    }
                },
            ) { Text("Clear cache") }
        },
    )
}

@Composable
private fun Section(title: String) {
    Text(
        title,
        Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 4.dp),
        color = MaterialTheme.colorScheme.primary,
        style = MaterialTheme.typography.titleSmall,
    )
}

@Composable
private fun Note(text: String) {
    Text(
        text,
        Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
private fun Choice(label: String, selected: Boolean, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(label) },
        leadingContent = { RadioButton(selected = selected, onClick = null) },
        modifier = Modifier.selectable(selected, role = Role.RadioButton, onClick = onClick),
    )
}

@Composable
private fun Toggle(label: String, on: Boolean, onChange: (Boolean) -> Unit) {
    ListItem(
        headlineContent = { Text(label) },
        trailingContent = { Switch(checked = on, onCheckedChange = null) },
        modifier = Modifier.toggleable(on, role = Role.Switch, onValueChange = onChange),
    )
}

@Composable
private fun Info(label: String, value: String) {
    ListItem(headlineContent = { Text(label) }, supportingContent = { Text(value) })
}
