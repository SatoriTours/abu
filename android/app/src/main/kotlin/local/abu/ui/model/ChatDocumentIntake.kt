package local.abu.ui.model

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import local.abu.data.ChatException
import local.abu.data.MAX_DOCUMENT_UPLOAD_BYTES
import java.io.ByteArrayOutputStream
import java.io.InputStream

/** Identity, not equality of inputs alone, distinguishes selection A → B → A. */
internal class DocumentPreviewGate<T> {
    class Request<T>(val inputs: T)
    private var current: Request<T>? = null
    var hasWindowFocus by mutableStateOf(false)
        private set

    fun setWindowFocused(focused: Boolean) {
        hasWindowFocus = focused
        if (!focused) invalidate()
    }

    fun begin(inputs: T): Request<T>? =
        if (hasWindowFocus) Request(inputs).also { current = it } else null

    fun invalidate() { current = null }
    fun matches(request: Request<T>, live: T): Boolean =
        hasWindowFocus && current === request && live == request.inputs
    fun consume(request: Request<T>, live: T): Boolean {
        if (!matches(request, live)) return false
        invalidate()
        return true
    }
}

internal fun ChatException.endsDocumentWrite(): Boolean = when (code) {
    "documents_unavailable", "pdf_extraction_unavailable" -> true
    "document_in_use", "invalid_response", "response_too_large" -> false
    else -> statusCode in listOf(400, 401, 403, 404, 409, 413, 415, 422)
}

internal class StagedChatDocument(val name: String, val bytes: ByteArray)

internal fun readDocumentBytes(stream: InputStream): ByteArray {
    val output = ByteArrayOutputStream()
    val block = ByteArray(16 * 1024)
    while (true) {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        val count = stream.read(block, 0, minOf(block.size, MAX_DOCUMENT_UPLOAD_BYTES - output.size() + 1))
        if (count == -1) break
        if (count == 0) throw ChatException("无法完整读取文件，请重新选择", "invalid_document")
        if (output.size() + count > MAX_DOCUMENT_UPLOAD_BYTES) {
            throw ChatException("文件超过 4 MiB 上限，未上传", "document_limit")
        }
        output.write(block, 0, count)
    }
    if (output.size() == 0) throw ChatException("文件为空，未上传", "empty_document")
    return output.toByteArray()
}

internal suspend fun stageChatDocument(context: Context, uri: Uri, allowImages: Boolean = false): StagedChatDocument = runInterruptible(Dispatchers.IO) {
    if (uri.scheme != "content") throw ChatException("请选择系统文件访问器中的文件", "invalid_document")
    val resolver = context.contentResolver
    val (name, size) = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
        ?.use { row ->
            if (!row.moveToFirst()) null else {
                val nameIndex = row.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIndex = row.getColumnIndex(OpenableColumns.SIZE)
                val displayName = if (nameIndex >= 0) row.getString(nameIndex) else null
                displayName to (if (sizeIndex >= 0 && !row.isNull(sizeIndex)) row.getLong(sizeIndex) else null)
            }
        } ?: (null to null)
    if (name.isNullOrBlank() || name != name.trim() || name.codePointCount(0, name.length) > 120 ||
        hasLoneSurrogate(name) || name.codePoints().anyMatch { it in 0..31 || it in 127..159 ||
            it == '/'.code || it == '\\'.code || it == ':'.code || Character.getType(it) == Character.FORMAT.toInt() }) {
        throw ChatException("文件名不合法，请重命名后重新选择", "invalid_document_name")
    }
    when (name.substringAfterLast('.', "").lowercase()) {
        "txt", "md", "markdown", "csv", "docx", "pdf" -> Unit
        "jpg", "jpeg", "png" -> if (!allowImages) throw ChatException("请用图片入口", "unsupported_document_format")
        else -> throw ChatException("只支持 TXT、Markdown、CSV、DOCX 和 PDF，未上传", "unsupported_document_format")
    }
    if (size != null && size > MAX_DOCUMENT_UPLOAD_BYTES) {
        throw ChatException("文件超过 4 MiB 上限，未上传", "document_limit")
    }
    val bytes = resolver.openInputStream(uri)?.use(::readDocumentBytes)
        ?: throw ChatException("无法读取所选文件，请重新选择", "invalid_document")
    StagedChatDocument(name, bytes)
}
