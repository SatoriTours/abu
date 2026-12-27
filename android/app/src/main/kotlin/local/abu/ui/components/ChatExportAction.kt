package local.abu.ui.components

import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import local.abu.data.ChatClient
import local.abu.data.ChatException
import local.abu.data.readDocument
import local.abu.ui.model.writeChatExport
import java.io.File
import java.io.IOException

private val localDocumentAuthorities = setOf(
    "com.android.externalstorage.documents",
    "com.android.providers.downloads.documents",
    "com.android.providers.media.documents",
)

private class CreateLocalTextDocument : ActivityResultContracts.CreateDocument("text/plain") {
    override fun createIntent(context: android.content.Context, input: String): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

internal class ChatExportProgress {
    private enum class Phase { Idle, Writing, Cancelling }
    private var phase by mutableStateOf(Phase.Idle)
    val busy get() = phase != Phase.Idle
    val cancelling get() = phase == Phase.Cancelling

    fun start() { phase = Phase.Writing }

    fun cancel(): Boolean {
        if (phase != Phase.Writing) return false
        phase = Phase.Cancelling
        return true
    }

    fun finish(): Boolean {
        val wasCancelled = cancelling
        phase = Phase.Idle
        return wasCancelled
    }
}

@Composable
internal fun ChatExportAction(
    requested: Boolean,
    client: ChatClient,
    token: String,
    botId: String,
    sessionId: String,
    title: String,
    isCurrent: () -> Boolean,
    onUnauthorized: () -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var picking by remember { mutableStateOf(false) }
    var work by remember { mutableStateOf<Job?>(null) }
    val progress = remember { ChatExportProgress() }
    var result by remember { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(remember { CreateLocalTextDocument() }) { target: Uri? ->
        val wasPicking = picking
        picking = false
        if (target == null) {
            if (wasPicking) onClose()
            return@rememberLauncherForActivityResult
        }
        if (target.scheme != "content" || target.authority !in localDocumentAuthorities) {
            if (wasPicking) result = "请选择设备存储中的本地文件位置。"
            return@rememberLauncherForActivityResult
        }
        if (!wasPicking) return@rememberLauncherForActivityResult
        val resolver = context.contentResolver
        progress.start()
        work = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            var committed = false
            try {
                if (!isCurrent()) throw CancellationException()
                withContext(Dispatchers.IO) {
                    val staging = File.createTempFile("abu-chat-export-", ".txt", context.cacheDir)
                    try {
                        staging.bufferedWriter().use { output ->
                            writeChatExport(output, botId, sessionId, title, token, history = { before ->
                                client.loadHistory(token, botId, sessionId, before = before, limit = 40)
                            }) { sourceScope, id, offset, limit ->
                                client.readDocument(token, sourceScope, id, offset, limit)
                            }
                        }
                        ensureActive()
                        val sink = resolver.openOutputStream(target, "wt") ?: throw IOException("No local output stream")
                        sink.use { output ->
                            staging.inputStream().use { input ->
                                val buffer = ByteArray(64 * 1024)
                                while (true) {
                                    ensureActive()
                                    val size = input.read(buffer)
                                    if (size < 0) break
                                    output.write(buffer, 0, size)
                                }
                            }
                        }
                        ensureActive()
                    } finally {
                        staging.delete()
                    }
                }
                if (!isCurrent()) throw CancellationException()
                committed = true
                result = "会话已导出到所选本地位置。"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                if (isCurrent()) {
                    if ((e as? ChatException)?.statusCode == 401) onUnauthorized()
                    else result = (e as? ChatException)?.message ?: "导出失败。请检查会话记录和本地位置后重试。"
                }
            } finally {
                if (!committed) withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                    runCatching { DocumentsContract.deleteDocument(resolver, target) }
                }
                if (progress.finish()) result = "已取消导出。"
            }
        }
    }
    if (!requested || picking) return
    fun dismiss() {
        if (progress.busy) {
            if (progress.cancel()) work?.cancel()
        } else {
            result = null
            onClose()
        }
    }
    AlertDialog(
        onDismissRequest = ::dismiss,
        title = { Text("导出「$title」") },
        text = { Text(result ?: if (progress.busy) {
            if (progress.cancelling) "正在取消导出…" else "正在读取与保存完整会话…"
        } else {
            "将正文、回复、时间和可读取的来源保存为本地文本。请选择设备上的保存位置。"
        }) },
        confirmButton = {
            when {
                result != null -> TextButton(onClick = ::dismiss) { Text("关闭") }
                !progress.busy -> TextButton(onClick = {
                    picking = true
                    try {
                        picker.launch("abu-conversation.txt")
                    } catch (_: android.content.ActivityNotFoundException) {
                        picking = false
                        result = "此设备没有可用的本地文件选择器。"
                    }
                }) { Text("确认并选择位置") }
            }
        },
        dismissButton = {
            if (result == null) TextButton(enabled = !progress.cancelling, onClick = ::dismiss) { Text("取消") }
        },
    )
}
