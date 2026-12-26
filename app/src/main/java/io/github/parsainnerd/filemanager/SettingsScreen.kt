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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.parsainnerd.filemanager.core.SortKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val PROJECT = "github.com/parsaiNNerd/innerd-files"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(hasAccess: Boolean = true, onRequestAccess: () -> Unit = {}, onBack: () -> Unit) {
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
                title = { Text(stringResource(R.string.settings_title)) },
                navigationIcon = { BackButton(onBack) },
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
            Section(stringResource(R.string.settings_section_permissions))
            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_all_files_access)) },
                supportingContent = {
                    Text(
                        stringResource(
                            if (hasAccess) R.string.settings_granted else R.string.settings_not_granted,
                        ),
                    )
                },
                trailingContent = {
                    if (!hasAccess) {
                        TextButton(onClick = onRequestAccess) {
                            Text(stringResource(R.string.action_allow_access))
                        }
                    }
                },
            )

            HorizontalDivider()
            Section(stringResource(R.string.settings_section_language))
            AppLanguage.values().forEach { lang ->
                Choice(stringResource(lang.labelRes), lang == Prefs.language) {
                    Prefs.chooseLanguage(lang)
                }
            }

            HorizontalDivider()
            Section(stringResource(R.string.settings_section_theme))
            ThemeMode.values().forEach { mode ->
                Choice(stringResource(mode.labelRes), mode == Prefs.theme) {
                    Prefs.chooseTheme(mode)
                }
            }

            HorizontalDivider()
            Section(stringResource(R.string.settings_section_files))
            Toggle(stringResource(R.string.show_hidden_files), Prefs.showHidden) {
                Prefs.toggleHidden()
            }

            HorizontalDivider()
            Section(stringResource(R.string.settings_section_default_sort))
            if (sort == null) {
                Note(stringResource(R.string.settings_sort_note))
            }
            listOf(
                SortKey.NAME to R.string.sort_name,
                SortKey.DATE to R.string.sort_date,
                SortKey.SIZE to R.string.sort_size,
                SortKey.TYPE to R.string.sort_type,
            ).forEach { (key, labelRes) ->
                Choice(stringResource(labelRes), sort?.key == key) {
                    Prefs.choose(base.copy(key = key))
                }
            }
            Spacer(Modifier.height(8.dp))
            Choice(stringResource(R.string.sort_ascending), sort?.ascending == true) {
                Prefs.choose(base.copy(ascending = true))
            }
            Choice(stringResource(R.string.sort_descending), sort?.ascending == false) {
                Prefs.choose(base.copy(ascending = false))
            }
            Toggle(stringResource(R.string.sort_folders_first), base.foldersFirst) { on ->
                Prefs.choose(base.copy(foldersFirst = on))
            }

            HorizontalDivider()
            Section(stringResource(R.string.settings_section_trash_auto))
            Note(stringResource(R.string.settings_trash_note))
            listOf(
                0 to R.string.trash_never,
                7 to R.string.trash_7_days,
                30 to R.string.trash_30_days,
            ).forEach { (days, labelRes) ->
                Choice(stringResource(labelRes), days == Prefs.trashDays) {
                    Prefs.chooseTrashDays(days)
                }
            }

            HorizontalDivider()
            Section(stringResource(R.string.settings_section_storage))
            ThumbnailCacheRow()

            HorizontalDivider()
            Section(stringResource(R.string.settings_section_about))
            Info(stringResource(R.string.settings_about_app_name), stringResource(R.string.app_name))
            Info(
                stringResource(R.string.settings_about_version),
                version ?: stringResource(R.string.settings_about_version_unknown),
            )
            Info(stringResource(R.string.settings_about_package), context.packageName)
            Info(
                stringResource(R.string.settings_about_built_with),
                stringResource(R.string.settings_about_built_with_value),
            )
            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_about_source)) },
                supportingContent = {
                    Text(PROJECT, color = MaterialTheme.colorScheme.primary)
                },
                modifier = Modifier.clickable {
                    try {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse("https://$PROJECT")),
                        )
                    } catch (e: Exception) {
                        FileOps.error = context.getString(R.string.error_no_browser)
                    }
                },
            )
        }
    }
}

@Composable
private fun ThumbnailCacheRow() {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val scope = rememberCoroutineScope()
    var cleared by remember { mutableStateOf(0) }
    val size by produceState<Long?>(null, cleared) {
        value = withContext(Dispatchers.IO) { ThumbnailDisk.size(appContext) }
    }
    ListItem(
        headlineContent = { Text(stringResource(R.string.settings_thumbnail_cache)) },
        supportingContent = {
            Text(
                size?.let { Formatter.formatShortFileSize(appContext, it) }
                    ?: stringResource(R.string.settings_counting),
            )
        },
        trailingContent = {
            TextButton(
                onClick = {
                    scope.launch {
                        withContext(Dispatchers.IO) { clearThumbnails(appContext) }
                        cleared++
                    }
                },
            ) { Text(stringResource(R.string.action_clear_cache)) }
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
