package io.github.parsainnerd.filemanager

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.parsainnerd.filemanager.core.PdfDocument
import io.github.parsainnerd.filemanager.core.PdfException
import io.github.parsainnerd.filemanager.core.PdfOutlineItem
import io.github.parsainnerd.filemanager.core.PdfSize
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A PDF on disk. [key] identifies it for the remembered page and zoom. */
class PdfSource(val file: File, val name: String, val key: String)

class PdfOpened(
    val source: PdfSource,
    val document: PdfDocument,
    val sizes: List<PdfSize>,
    val outline: List<PdfOutlineItem>,
)

private sealed interface PdfState {
    data object Loading : PdfState
    class Password(val wrong: Boolean) : PdfState
    class Failed(val message: String) : PdfState
    class Ready(val pdf: PdfOpened) : PdfState
}

class PdfActivity : ComponentActivity() {
    private var state by mutableStateOf<PdfState>(PdfState.Loading)
    private var source: PdfSource? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.attach(applicationContext)
        enableEdgeToEdge()
        setContent {
            val dark = when (Prefs.theme) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }
            LaunchedEffect(dark) {
                val style = SystemBarStyle.auto(
                    android.graphics.Color.TRANSPARENT,
                    android.graphics.Color.TRANSPARENT,
                ) { dark }
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
            }
            ProvideAppLocale {
            MaterialTheme(colorScheme = appColors(dark)) {
                Surface(Modifier.fillMaxSize()) {
                    when (val now = state) {
                        is PdfState.Ready -> PdfViewer(now.pdf, onBack = { finish() })
                        is PdfState.Password -> PasswordDialog(now.wrong)
                        is PdfState.Failed -> Column(
                            Modifier.fillMaxSize().safeDrawingPadding().padding(32.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(now.message)
                            Spacer(Modifier.height(16.dp))
                            Button(onClick = { finish() }) { Text(stringResource(R.string.action_back)) }
                        }
                        PdfState.Loading -> Box(contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                    }
                }
            }
            }
        }
        load(null)
    }

    override fun onDestroy() {
        // A search still running keeps the document alive until it stops.
        (state as? PdfState.Ready)?.pdf?.document?.close()
        super.onDestroy()
    }

    @Composable
    private fun PasswordDialog(wrong: Boolean) {
        var text by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { finish() },
            title = { Text(stringResource(R.string.pdf_password_title)) },
            text = {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    singleLine = true,
                    isError = wrong,
                    supportingText = { if (wrong) Text(stringResource(R.string.pdf_wrong_password)) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
            },
            confirmButton = {
                TextButton(onClick = { load(text) }, enabled = text.isNotEmpty()) { Text(stringResource(R.string.action_open)) }
            },
            dismissButton = { TextButton(onClick = { finish() }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }

    private val scope = kotlinx.coroutines.MainScope()

    private fun load(password: String?) {
        state = PdfState.Loading
        scope.launch {
            val next = withContext(Dispatchers.IO) {
                try {
                    val pdf = source ?: resolve().also { source = it }
                    val document = PdfDocument.open(pdf.file.absolutePath, password)
                    PdfState.Ready(
                        PdfOpened(pdf, document, document.pageSizes(), document.outline()),
                    )
                } catch (e: PdfException.PasswordRequired) {
                    PdfState.Password(false)
                } catch (e: PdfException.WrongPassword) {
                    PdfState.Password(true)
                } catch (e: PdfException) {
                    PdfState.Failed(e.message ?: localizedContext(this@PdfActivity).getString(R.string.pdf_cannot_open))
                } catch (e: Throwable) {
                    PdfState.Failed(localizedContext(this@PdfActivity).getString(R.string.pdf_cannot_open))
                }
            }
            if (isDestroyed) (next as? PdfState.Ready)?.pdf?.document?.close() else state = next
        }
    }

    /** Our own path, a file link, or a copy of what another app hands over. */
    private fun resolve(): PdfSource {
        intent.getStringExtra(EXTRA_PATH)?.let { return fromFile(File(it)) }
        val uri = intent.data ?: throw IllegalStateException(localizedContext(this).getString(R.string.pdf_no_file))
        if (uri.scheme == "file") return fromFile(File(uri.path.orEmpty()))
        return copy(this, uri)
    }

    private fun fromFile(file: File) = PdfSource(file, file.name, file.absolutePath)

    private fun copy(context: Context, uri: Uri): PdfSource {
        var name = "document.pdf"
        context.contentResolver
            .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) name = it.getString(0) ?: name }
        name = name.replace('/', '_').takeLast(120)
        val root = File(context.cacheDir, "opened")
        // Old copies are removed after a day; newer ones may still be open.
        val old = System.currentTimeMillis() - 24 * 60 * 60 * 1000
        root.listFiles()?.filter { it.lastModified() < old }?.forEach { it.deleteRecursively() }
        val folder = File(root, System.nanoTime().toString()).apply { mkdirs() }
        val file = File(folder, name)
        context.contentResolver.openInputStream(uri)!!.use { input ->
            file.outputStream().use { input.copyTo(it) }
        }
        return PdfSource(file, name, "$name:${file.length()}")
    }

    companion object {
        const val EXTRA_PATH = "path"
    }
}
