package local.abu.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/** Keep the exit visible; everything else scrolls even with the IME or a large system font. */
@Composable
internal fun ChatExtrasDialog(title: String, onClose: () -> Unit, pageKey: Any, body: LazyListScope.() -> Unit) {
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = onClose) { Text("返回") }
                }
                HorizontalDivider()
                key(pageKey) {
                    LazyColumn(
                        Modifier.weight(1f).fillMaxWidth().clipToBounds(),
                        contentPadding = PaddingValues(14.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        content = body,
                    )
                }
            }
        }
    }
}

@Composable
internal fun ExtraAction(label: String, enabled: Boolean = true, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, enabled = enabled) { Text(label) }
}

@Composable
internal fun ExtraNotice(error: String?, notice: String?) {
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    if (error == null) notice?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
}

internal class ChatConfirmation(val title: String, val message: String, val verb: String, val act: () -> Unit)

@Composable
internal fun ChatConfirmationDialog(confirmation: ChatConfirmation?, close: () -> Unit) {
    confirmation ?: return
    AlertDialog(onDismissRequest = close, title = { Text(confirmation.title) },
        text = { Text(confirmation.message, Modifier.verticalScroll(rememberScrollState())) },
        dismissButton = { TextButton(onClick = close) { Text("取消") } },
        confirmButton = { TextButton(onClick = { close(); confirmation.act() }) { Text(confirmation.verb) } })
}

@Composable
internal fun ExtraTextField(label: String, text: String, limit: Int, enabled: Boolean, change: (String) -> Unit) {
    val count = text.trim().let { it.codePointCount(0, it.length) }
    OutlinedTextField(value = text, onValueChange = change, modifier = Modifier.fillMaxWidth(), enabled = enabled,
        minLines = 2, maxLines = 6, label = { Text(label) }, isError = count > limit,
        supportingText = { Text(if (count > limit) "请缩短内容：$count / $limit" else "$count / $limit") })
}
