package io.github.parsainnerd.filemanager

import android.os.SystemClock
import android.text.format.Formatter
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.parsainnerd.filemanager.core.ConflictPolicy
import io.github.parsainnerd.filemanager.core.FileEntry
import kotlinx.coroutines.delay

/**
 * Bar with Paste and Cancel, shown while something is copied or cut.
 * [folder] is null where there is no folder to paste into.
 */
@Composable
fun PasteBar(folder: String?) {
    val clip = FileOps.clip ?: return
    val context = LocalContext.current
    FloatingBar {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(
                        if (clip.cut) R.string.paste_move_label else R.string.paste_copy_label,
                        clip.label(context),
                    ),
                    style = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (folder == null) {
                    Text(
                        stringResource(R.string.paste_open_folder),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            TextButton(onClick = FileOps::clear) { Text(stringResource(R.string.action_cancel)) }
            Button(
                onClick = { if (folder != null) FileOps.paste(folder) },
                enabled = folder != null,
            ) { Text(stringResource(R.string.action_paste)) }
        }
    }
}

@Composable
fun RenameDialog(entry: FileEntry, onDismiss: () -> Unit, onRename: (String) -> Unit) {
    var value by remember(entry.path) {
        mutableStateOf(TextFieldValue(entry.name, TextRange(0, entry.name.length)))
    }
    val focus = remember { FocusRequester() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.dialog_rename_title)) },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                modifier = Modifier.focusRequester(focus),
                textStyle = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { onRename(value.text) }),
            )
            // Inside the dialog content, so the field exists when this runs.
            LaunchedEffect(Unit) { focus.requestFocus() }
        },
        confirmButton = {
            TextButton(onClick = { onRename(value.text) }) {
                Text(stringResource(R.string.action_rename))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@Composable
fun ConfirmDialog(
    message: String,
    action: String,
    destructive: Boolean = false,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        text = { Text(message) },
        confirmButton = {
            TextButton(
                onClick = {
                    onDismiss()
                    onConfirm()
                },
            ) {
                Text(
                    action,
                    color = if (destructive) MaterialTheme.colorScheme.error else Color.Unspecified,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@Composable
fun NewFolderDialog(onDismiss: () -> Unit, onCreate: (String) -> Unit) {
    var name by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.dialog_new_folder_title)) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                modifier = Modifier.focusRequester(focus),
                label = { Text(stringResource(R.string.dialog_name_label)) },
                textStyle = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { onCreate(name) }),
            )
            LaunchedEffect(Unit) { focus.requestFocus() }
        },
        confirmButton = {
            TextButton(onClick = { onCreate(name) }) {
                Text(stringResource(R.string.action_create))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

/** Progress, name conflict and error dialogs. */
@Composable
fun OperationDialogs() {
    FileOps.operation?.let { ProgressDialog(it) }
    FileOps.notice?.let { message ->
        AlertDialog(
            onDismissRequest = { FileOps.notice = null },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = { FileOps.notice = null }) {
                    Text(stringResource(R.string.action_ok))
                }
            },
        )
    }
    FileOps.conflict?.let { destination ->
        AlertDialog(
            onDismissRequest = { FileOps.conflict = null },
            title = { Text(stringResource(R.string.dialog_name_exists_title)) },
            text = { Text(stringResource(R.string.dialog_name_exists_message)) },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    TextButton(
                        onClick = { FileOps.paste(destination, ConflictPolicy.OVERWRITE) },
                    ) { Text(stringResource(R.string.dialog_overwrite_all), color = MaterialTheme.colorScheme.error) }
                    TextButton(
                        onClick = { FileOps.paste(destination, ConflictPolicy.KEEP_BOTH) },
                    ) { Text(stringResource(R.string.dialog_keep_both)) }
                    TextButton(onClick = { FileOps.conflict = null }) {
                        Text(stringResource(R.string.action_cancel))
                    }
                }
            },
        )
    }
    FileOps.error?.let { message ->
        AlertDialog(
            onDismissRequest = { FileOps.error = null },
            title = { Text(stringResource(R.string.dialog_error_title)) },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = { FileOps.error = null }) {
                    Text(stringResource(R.string.action_ok))
                }
            },
        )
    }
}

/** Appears only if the operation takes more than half a second. */
@Composable
private fun ProgressDialog(operation: Operation) {
    var visible by remember(operation) { mutableStateOf(false) }
    LaunchedEffect(operation) {
        delay(500 - (SystemClock.elapsedRealtime() - operation.started))
        visible = true
    }
    if (!visible) return

    val progress = operation.progress
    val percent = progress?.percent()
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = {},
        title = {
            Text(
                if (operation.cancelling) stringResource(R.string.op_cancelling)
                else operation.label,
            )
        },
        text = {
            if (operation.token == null) {
                CircularProgressIndicator()
            } else {
                Column(Modifier.fillMaxWidth()) {
                    if (progress == null || percent == null) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(
                            progress = { percent / 100f },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(8.dp))
                        val done = Formatter.formatShortFileSize(context, progress.doneBytes.toLong())
                        val total = Formatter.formatShortFileSize(context, progress.totalBytes.toLong())
                        Text(stringResource(R.string.progress_percent_detail, percent, done, total))
                        Text(
                            progress.current,
                            style = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (operation.token != null) {
                TextButton(onClick = FileOps::cancel, enabled = !operation.cancelling) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        },
    )
}
