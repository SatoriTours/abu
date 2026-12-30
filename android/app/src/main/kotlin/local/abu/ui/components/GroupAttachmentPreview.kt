package local.abu.ui.components

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import local.abu.data.GroupAttachment
import java.io.File

@Composable
internal fun GroupAttachmentPreview(item: GroupAttachment, initial: ByteArray, reload: suspend () -> ByteArray, ask: (() -> Unit)?, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var page by remember(item) { mutableIntStateOf(0) }
    var count by remember(item) { mutableIntStateOf(0) }
    var bitmap by remember(item) { mutableStateOf<Bitmap?>(null) }
    var notice by remember(item) { mutableStateOf("") }
    var saving by remember(item) { mutableStateOf(false) }
    val destination = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(item.mime)) { uri ->
        if (uri != null) scope.launch {
            saving = true
            try {
                val bytes = reload()
                withContext(Dispatchers.IO) {
                    require(uri.scheme == "content")
                    requireNotNull(context.contentResolver.openOutputStream(uri)).use { it.write(bytes) }
                }
                notice = "已保存文件"
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                notice = "无法保存文件，请重新核对群成员身份"
            } finally {
                saving = false
            }
        }
    }
    LaunchedEffect(item, page) {
        if (!item.mime.startsWith("image/") && item.mime != "application/pdf") return@LaunchedEffect
        bitmap = null
        try {
            val (rendered, pages) = withContext(Dispatchers.IO) {
                if (item.mime.startsWith("image/")) BitmapFactory.decodeByteArray(initial, 0, initial.size) to 0
                else {
                    val temp = File.createTempFile("group-preview-", ".pdf", context.cacheDir)
                    try {
                        temp.writeBytes(initial)
                        PdfRenderer(ParcelFileDescriptor.open(temp, ParcelFileDescriptor.MODE_READ_ONLY)).use { doc ->
                            doc.openPage(page).use { source ->
                                val scale = minOf(1f, 1200f / maxOf(source.width, source.height))
                                val image = Bitmap.createBitmap(maxOf(1, (source.width * scale).toInt()),
                                    maxOf(1, (source.height * scale).toInt()), Bitmap.Config.ARGB_8888)
                                image.eraseColor(Color.WHITE)
                                source.render(image, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                image to doc.pageCount
                            }
                        }
                    } finally { temp.delete() }
                }
            }
            bitmap = rendered
            count = pages
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            notice = "无法内嵌预览，可保存后用本机应用查看"
        }
    }
    AlertDialog(onDismissRequest = close, title = { Text(item.name) }, text = {
        Column {
            bitmap?.let { Image(it.asImageBitmap(), item.name, Modifier.fillMaxWidth().heightIn(max = 280.dp)) }
            if (item.mime == "text/plain") {
                Text(initial.decodeToString(endIndex = minOf(initial.size, 48 * 1024)),
                    Modifier.heightIn(max = 180.dp).verticalScroll(rememberScrollState()))
                if (initial.size > 48 * 1024) Text("预览前 48 KiB，可保存全文。")
            }
            if (ask != null) TextButton(enabled = !saving, onClick = ask) { Text("用此材料问答") }
            if (count > 1) Row {
                TextButton(enabled = page > 0, onClick = { page-- }) { Text("上一页") }
                Text("${page + 1} / $count")
                TextButton(enabled = page + 1 < count, onClick = { page++ }) { Text("下一页") }
            }
            if (notice.isNotEmpty()) Text(notice)
        }
    }, confirmButton = {
        TextButton(enabled = !saving, onClick = { destination.launch(item.name) }) { Text("保存文件") }
    }, dismissButton = { TextButton(onClick = close) { Text("关闭") } })
}
