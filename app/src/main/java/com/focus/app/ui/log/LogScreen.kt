package com.focus.app.ui.log

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import com.focus.app.R
import com.focus.app.domain.DiagnosticLog
import com.focus.app.ui.components.FocusScreen
import com.focus.app.ui.components.NoteText
import com.focus.app.ui.components.PrimaryButton
import com.focus.app.ui.components.SecondaryButton
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Lines shown on screen. The saved file always has the whole log. */
private const val SHOWN_LINES = 300

/**
 * The diagnostic log: what fOCUS and Shizuku did and what the system answered, newest at the bottom.
 * Text can be selected and copied, and the whole log can be saved as a .txt file to a place the person picks.
 */
@Composable
fun LogScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var tail by remember { mutableStateOf<DiagnosticLog.Tail?>(null) }
    var messageRes by remember { mutableStateOf<Int?>(null) }

    fun reload() {
        scope.launch { tail = withContext(Dispatchers.IO) { DiagnosticLog.tail(SHOWN_LINES) } }
    }

    fun clearLog() {
        scope.launch {
            withContext(Dispatchers.IO) { DiagnosticLog.clear() }
            messageRes = null
            tail = withContext(Dispatchers.IO) { DiagnosticLog.tail(SHOWN_LINES) }
        }
    }

    LaunchedEffect(Unit) { reload() }

    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) {
            scope.launch {
                val ok = withContext(Dispatchers.IO) { saveTo(context, uri) }
                messageRes = if (ok) R.string.log_saved else R.string.log_save_failed
            }
        }
    }

    FocusScreen(
        title = stringResource(R.string.log_title),
        onBack = onBack,
        actions = {
            PrimaryButton(stringResource(R.string.log_save), { saver.launch(fileName()) })
            SecondaryButton(stringResource(R.string.log_refresh), { messageRes = null; reload() })
            SecondaryButton(stringResource(R.string.log_clear), { clearLog() })
        },
    ) {
        messageRes?.let { NoteText(stringResource(it)) }
        val current = tail
        when {
            current == null -> NoteText(stringResource(R.string.home_loading))
            current.totalLines == 0 -> NoteText(stringResource(R.string.log_empty))
            else -> {
                NoteText(stringResource(R.string.log_note, current.shownLines, current.totalLines))
                SelectionContainer {
                    Text(
                        text = current.text,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                }
            }
        }
    }
}

private fun fileName(): String =
    "focus-log-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".txt"

/** Writes the whole log to the file the person picked. False if it could not be written. */
private fun saveTo(context: Context, uri: Uri): Boolean = try {
    val text = DiagnosticLog.readAll()
    context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray(Charsets.UTF_8)) } != null
} catch (_: Exception) {
    false
}
