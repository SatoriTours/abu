package local.abu.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import local.abu.data.ChatException

internal sealed interface EarlySummary {
    data object Loading : EarlySummary
    data object Empty : EarlySummary
    data object Unauthorized : EarlySummary
    data class Content(val text: String) : EarlySummary
    data class Unavailable(val message: String) : EarlySummary
}

internal suspend fun readEarlySummary(
    isCurrent: () -> Boolean,
    load: suspend () -> String,
): EarlySummary? {
    currentCoroutineContext().ensureActive()
    if (!isCurrent()) return null
    val result = try {
        val text = load()
        if (text.isBlank()) EarlySummary.Empty else EarlySummary.Content(text)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: ChatException) {
        when {
            failure.statusCode == 401 || failure.code == "unauthorized" -> EarlySummary.Unauthorized
            failure.code == "session_not_found" || failure.code == "bot_not_found" ->
                EarlySummary.Unavailable("这个会话或角色已不可用。")
            failure.statusCode in setOf(404, 405, 501) ->
                EarlySummary.Unavailable("当前服务版本不提供早期摘要。")
            else -> EarlySummary.Unavailable("暂时无法读取早期摘要，请重试。")
        }
    }
    currentCoroutineContext().ensureActive()
    return result.takeIf { isCurrent() }
}

@Composable
internal fun ChatEarlySummaryDialog(
    sessionTitle: String,
    version: String?,
    isCurrent: () -> Boolean,
    onUnauthorized: () -> Unit,
    onClose: () -> Unit,
    load: suspend () -> String,
) {
    var attempt by remember { mutableIntStateOf(0) }
    var result by remember(version, attempt) { mutableStateOf<EarlySummary>(EarlySummary.Loading) }
    LaunchedEffect(version, attempt) {
        val next = readEarlySummary(isCurrent, load) ?: return@LaunchedEffect
        result = next
        if (next == EarlySummary.Unauthorized) onUnauthorized()
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("早期摘要") },
        text = {
            Column(
                Modifier.heightIn(max = 384.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(sessionTitle, style = MaterialTheme.typography.labelLarge)
                when (val shown = result) {
                    EarlySummary.Loading -> Text("正在读取早期摘要…")
                    EarlySummary.Empty -> Text("当前会话暂无早期摘要。")
                    EarlySummary.Unauthorized -> Text("登录状态已失效，请重新登录。")
                    is EarlySummary.Content -> SelectionContainer { Text(shown.text) }
                    is EarlySummary.Unavailable -> Text(shown.message, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = { TextButton(onClose) { Text("关闭") } },
        dismissButton = {
            if (result is EarlySummary.Unavailable) TextButton(onClick = { attempt++ }) { Text("重试") }
        },
    )
}
