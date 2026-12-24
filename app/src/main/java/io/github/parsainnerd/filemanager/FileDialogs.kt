package io.github.parsainnerd.filemanager

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.parsainnerd.filemanager.core.ConflictPolicy
import io.github.parsainnerd.filemanager.core.FileEntry

/**
 * Bar with Paste and Cancel, shown while something is copied or cut.
 * [folder] is null where there is no folder to paste into.
 */
@Composable
fun PasteBar(folder: String?) {
    val clip = FileOps.clip ?: return
    Surface(tonalElevation = 3.dp) {
        Row(
            Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    "${if (clip.cut) "Move" else "Copy"}: ${clip.label}",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (folder == null) {
                    Text("Open a folder to paste", style = MaterialTheme.typography.bodySmall)
                }
            }
            TextButton(onClick = FileOps::clear) { Text("Cancel") }
            Button(
                onClick = { if (folder != null) FileOps.paste(folder) },
                enabled = folder != null,
            ) { Text("Paste") }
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
        title = { Text("Rename") },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                modifier = Modifier.focusRequester(focus),
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { onRename(value.text) }),
            )
            // Inside the dialog content, so the field exists when this runs.
            LaunchedEffect(Unit) { focus.requestFocus() }
        },
        confirmButton = { TextButton(onClick = { onRename(value.text) }) { Text("Rename") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
fun ConfirmDialog(message: String, action: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        text = { Text(message) },
        confirmButton = {
            TextButton(
                onClick = {
                    onDismiss()
                    onConfirm()
                },
            ) { Text(action) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
fun NewFolderDialog(onDismiss: () -> Unit, onCreate: (String) -> Unit) {
    var name by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New folder") },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                modifier = Modifier.focusRequester(focus),
                label = { Text("Name") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { onCreate(name) }),
            )
            LaunchedEffect(Unit) { focus.requestFocus() }
        },
        confirmButton = { TextButton(onClick = { onCreate(name) }) { Text("Create") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Progress, name conflict and error dialogs. */
@Composable
fun OperationDialogs() {
    FileOps.busy?.let { label ->
        AlertDialog(
            onDismissRequest = {},
            confirmButton = {},
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator()
                    Spacer(Modifier.width(16.dp))
                    Text(label)
                }
            },
        )
    }
    FileOps.conflict?.let { destination ->
        AlertDialog(
            onDismissRequest = { FileOps.conflict = null },
            title = { Text("Name already exists") },
            text = {
                Text(
                    "Some names are already in this folder. Overwriting replaces those " +
                        "items completely, including everything inside a folder.",
                )
            },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    TextButton(
                        onClick = { FileOps.paste(destination, ConflictPolicy.OVERWRITE) },
                    ) { Text("Overwrite all") }
                    TextButton(
                        onClick = { FileOps.paste(destination, ConflictPolicy.KEEP_BOTH) },
                    ) { Text("Keep both") }
                    TextButton(onClick = { FileOps.conflict = null }) { Text("Cancel") }
                }
            },
        )
    }
    FileOps.error?.let { message ->
        AlertDialog(
            onDismissRequest = { FileOps.error = null },
            title = { Text("Error") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = { FileOps.error = null }) { Text("OK") } },
        )
    }
}
