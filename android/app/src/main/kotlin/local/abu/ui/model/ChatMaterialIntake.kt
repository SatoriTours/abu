package local.abu.ui.model

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.util.Base64
import local.abu.data.ChatMaterial
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Locale
import java.util.UUID
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

internal const val MAX_TEXT_MATERIAL_CODE_POINTS = 3600
internal const val MAX_MATERIAL_NAME_CODE_POINTS = 120
internal const val MAX_IMAGE_MATERIAL_BYTES = 512 * 1024
internal const val MAX_IMAGE_MATERIAL_BASE64_LENGTH = 699_052
internal const val MAX_IMAGE_MATERIAL_DIMENSION = 4096
internal const val MAX_IMAGE_MATERIAL_PIXELS = 4_000_000L
internal const val MAX_PDF_MATERIAL_BYTES = 5 * 1024 * 1024
internal const val MAX_PDF_MATERIAL_PAGES = 10
internal const val MAX_RAW_TEXT_INPUT_BYTES = 64 * 1024
internal const val MAX_RAW_IMAGE_INPUT_BYTES = 20 * 1024 * 1024
private const val MAX_RAW_DECODE_DIMENSION = 16_384
private const val MAX_RAW_DECODE_PIXELS = 100_000_000L
private const val PDF_RENDER_TARGET_MAX_DIM = 1600
private const val MATERIAL_STAGING_DIR = "abu-material-staging"

internal sealed class MaterialPrepareResult<out T> {
    data class Ready<T>(val value: T) : MaterialPrepareResult<T>()
    data class Error(val message: String) : MaterialPrepareResult<Nothing>()
}

internal data class PreparedTextMaterial(
    val name: String,
    val text: String,
    val codePoints: Int,
)

internal data class RenderedPdfPage(
    val pageIndex: Int,
    val mime: String,
    val width: Int,
    val height: Int,
    val byteSize: Int,
    val base64Data: String,
    val previewBytes: ByteArray,
)

internal sealed class StagedMaterial {
    abstract val name: String
    abstract val isVisual: Boolean
    abstract fun toChatMaterial(modelId: String, destinationId: String): ChatMaterial
    open fun cleanup() {}

    data class Text(
        override val name: String,
        val text: String,
        val codePoints: Int,
    ) : StagedMaterial() {
        override val isVisual: Boolean get() = false
        override fun toChatMaterial(modelId: String, destinationId: String): ChatMaterial {
            require(destinationId.isNotBlank()) { "Missing frozen destinationId" }
            return ChatMaterial(name = name, mime = "text/plain", data = text, modelId = modelId, destinationId = destinationId)
        }
    }

    data class Image(
        override val name: String,
        val mime: String,
        val width: Int,
        val height: Int,
        val byteSize: Int,
        val base64Data: String,
        val previewBytes: ByteArray,
    ) : StagedMaterial() {
        override val isVisual: Boolean get() = true
        override fun toChatMaterial(modelId: String, destinationId: String): ChatMaterial {
            require(destinationId.isNotBlank()) { "Missing frozen destinationId" }
            return ChatMaterial(name = name, mime = mime, data = base64Data, modelId = modelId, destinationId = destinationId)
        }
    }

    data class Pdf(
        override val name: String,
        val tempFile: File,
        val fileBytes: Long,
        val pageCount: Int,
        val selectedPageIndex: Int,
        val renderedPage: RenderedPdfPage,
    ) : StagedMaterial() {
        override val isVisual: Boolean get() = true
        val pageMaterialName: String
            get() = formatPdfPageMaterialName(name, selectedPageIndex, pageCount)

        override fun toChatMaterial(modelId: String, destinationId: String): ChatMaterial {
            require(destinationId.isNotBlank()) { "Missing frozen destinationId" }
            return ChatMaterial(
                name = pageMaterialName,
                mime = renderedPage.mime,
                data = renderedPage.base64Data,
                modelId = modelId,
                destinationId = destinationId,
            )
        }

        override fun cleanup() {
            runCatching { if (tempFile.exists()) tempFile.delete() }
        }
    }
}

internal data class IncomingShareRequest(
    val id: String = UUID.randomUUID().toString(),
    val mimeType: String,
    val text: String? = null,
    val subject: String? = null,
    val streamUri: Uri? = null,
)

internal fun parseIncomingShareIntent(intent: Intent?): IncomingShareRequest? {
    if (intent == null || intent.action != Intent.ACTION_SEND) return null
    val mime = intent.type?.trim()?.lowercase().orEmpty()
    val stream: Uri? = if (Build.VERSION.SDK_INT >= 33) {
        intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
    } else {
        @Suppress("DEPRECATION")
        intent.getParcelableExtra(Intent.EXTRA_STREAM)
    }
    val text = intent.getStringExtra(Intent.EXTRA_TEXT)
    val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT)
    if (stream == null && text.isNullOrBlank()) return null
    return IncomingShareRequest(
        mimeType = mime.ifEmpty { if (stream == null) "text/plain" else "application/octet-stream" },
        text = text,
        subject = subject,
        streamUri = stream,
    )
}

internal fun sanitizeMaterialName(raw: String?, fallback: String): String {
    val cleaned = raw.orEmpty()
        .replace(Regex("[\\p{Cntrl}]+"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()
        .filterNot { it.isSurrogate() }
    val base = cleaned.ifEmpty { fallback }
    return truncateCodePoints(base, MAX_MATERIAL_NAME_CODE_POINTS).ifBlank { fallback }
}

internal fun formatPdfPageMaterialName(originalName: String, pageIndexZeroBased: Int, totalPages: Int): String {
    val pageNum = (pageIndexZeroBased + 1).coerceAtLeast(1)
    val suffix = if (totalPages > 0) " (第${pageNum}/${totalPages}页)" else " (第${pageNum}页)"
    val suffixCp = suffix.codePointCount(0, suffix.length)
    val base = sanitizeMaterialName(originalName, "文档.pdf")
    val maxBase = (MAX_MATERIAL_NAME_CODE_POINTS - suffixCp).coerceAtLeast(1)
    return truncateCodePoints(base, maxBase) + suffix
}

internal fun truncateCodePoints(text: String, maxCodePoints: Int): String {
    if (maxCodePoints <= 0) return ""
    val total = text.codePointCount(0, text.length)
    if (total <= maxCodePoints) return text
    return text.substring(0, text.offsetByCodePoints(0, maxCodePoints))
}

internal fun validateTextMaterial(name: String?, rawText: String): MaterialPrepareResult<PreparedTextMaterial> {
    val normalized = rawText.removePrefix("\uFEFF")
    if (normalized.trimChatSpace().isEmpty()) {
        return MaterialPrepareResult.Error("文本材料为空，请重新选择。")
    }
    if (normalized.codePoints().anyMatch { it in 0xd800..0xdfff }) {
        return MaterialPrepareResult.Error("文本包含不完整的字符编码，无法读取。")
    }
    val cp = normalized.codePointCount(0, normalized.length)
    if (cp > MAX_TEXT_MATERIAL_CODE_POINTS) {
        return MaterialPrepareResult.Error("文本材料超过 $MAX_TEXT_MATERIAL_CODE_POINTS 字符限制（当前 $cp 字符），请精简后再发送。")
    }
    val safeName = sanitizeMaterialName(name, "文本材料.txt")
    return MaterialPrepareResult.Ready(PreparedTextMaterial(safeName, normalized, cp))
}

internal fun validateTextBytes(name: String?, bytes: ByteArray): MaterialPrepareResult<PreparedTextMaterial> {
    if (bytes.isEmpty()) return MaterialPrepareResult.Error("文本文件为空，请重新选择。")
    val decoded = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: CharacterCodingException) {
        return MaterialPrepareResult.Error("无法识别为 UTF-8 纯文本文件，请确认文件格式。")
    }
    return validateTextMaterial(name, decoded)
}

internal fun validateImageSpec(width: Int, height: Int, byteSize: Int, mime: String): String? = when {
    mime !in setOf("image/jpeg", "image/png") -> "图片格式仅支持 JPEG 或 PNG。"
    width <= 0 || height <= 0 -> "无法识别图片尺寸。"
    width > MAX_IMAGE_MATERIAL_DIMENSION || height > MAX_IMAGE_MATERIAL_DIMENSION ->
        "图片宽高超过 $MAX_IMAGE_MATERIAL_DIMENSION 像素限制。"
    width.toLong() * height.toLong() > MAX_IMAGE_MATERIAL_PIXELS ->
        "图片总像素超过 400 万像素限制。"
    byteSize <= 0 -> "图片内容为空。"
    byteSize > MAX_IMAGE_MATERIAL_BYTES -> "图片体积超过 512 KiB 限制。"
    else -> null
}

internal fun computeTargetImageSize(
    width: Int,
    height: Int,
    maxDim: Int = MAX_IMAGE_MATERIAL_DIMENSION,
    maxPixels: Long = MAX_IMAGE_MATERIAL_PIXELS,
): Pair<Int, Int> {
    if (width <= 0 || height <= 0) return 1 to 1
    var scale = 1.0
    val longest = max(width, height)
    if (longest > maxDim) {
        scale = min(scale, maxDim.toDouble() / longest.toDouble())
    }
    val pixels = width.toDouble() * height.toDouble()
    if (pixels * scale * scale > maxPixels.toDouble()) {
        scale = min(scale, sqrt(maxPixels.toDouble() / pixels))
    }
    val outW = max(1, floor(width * scale).toInt())
    val outH = max(1, floor(height * scale).toInt())
    return outW to outH
}

internal fun computeDecodeSampleSize(rawWidth: Int, rawHeight: Int, reqMaxDim: Int = 2048): Int {
    if (rawWidth <= 0 || rawHeight <= 0) return 1
    var sample = 1
    while (rawWidth / (sample * 2) >= reqMaxDim || rawHeight / (sample * 2) >= reqMaxDim) {
        sample *= 2
    }
    return sample
}

internal fun readBoundedBytes(input: InputStream, maxBytes: Int): ByteArray? {
    val buffer = ByteArray(8192)
    val out = ByteArrayOutputStream()
    var total = 0
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        total += read
        if (total > maxBytes) return null
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}

internal fun copyBoundedToFile(input: InputStream, destination: File, maxBytes: Int): Long? {
    val parent = destination.parentFile
    if (parent != null && !parent.exists()) parent.mkdirs()
    val buffer = ByteArray(8192)
    var total = 0L
    return try {
        FileOutputStream(destination).use { out ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes.toLong()) {
                    return@use
                }
                out.write(buffer, 0, read)
            }
            out.flush()
        }
        if (total > maxBytes.toLong()) {
            destination.delete()
            null
        } else {
            total
        }
    } catch (e: Exception) {
        destination.delete()
        throw e
    }
}

internal fun formatByteSize(bytes: Long): String = when {
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> "${(bytes + 512L) / 1024L} KiB"
    else -> String.format(Locale.US, "%.1f MiB", bytes.toDouble() / (1024.0 * 1024.0))
}

internal fun classifyMaterialMime(mimeHint: String?, fileName: String?): String {
    val normalized = mimeHint?.substringBefore(';')?.trim()?.lowercase().orEmpty()
    if (normalized == "application/pdf") return "application/pdf"
    if (normalized == "image/jpeg" || normalized == "image/jpg") return "image/jpeg"
    if (normalized == "image/png") return "image/png"
    if (normalized.startsWith("image/")) return normalized
    if (normalized == "text/plain" || normalized == "text/markdown" || normalized == "text/csv") return "text/plain"
    val lowerName = fileName?.trim()?.lowercase().orEmpty()
    return when {
        lowerName.endsWith(".pdf") -> "application/pdf"
        lowerName.endsWith(".jpg") || lowerName.endsWith(".jpeg") -> "image/jpeg"
        lowerName.endsWith(".png") -> "image/png"
        lowerName.endsWith(".webp") -> "image/webp"
        lowerName.endsWith(".txt") || lowerName.endsWith(".md") || lowerName.endsWith(".log") ||
            lowerName.endsWith(".csv") || lowerName.endsWith(".json") -> "text/plain"
        else -> normalized.ifEmpty { "application/octet-stream" }
    }
}

internal object AndroidMaterialProcessor {
    fun stagingDir(context: Context): File = File(context.applicationContext.cacheDir, MATERIAL_STAGING_DIR)

    fun cleanupAllStaging(context: Context) {
        runCatching {
            val dir = stagingDir(context)
            if (dir.exists()) dir.deleteRecursively()
        }
    }

    fun prepareFromSharedText(subject: String?, text: String): MaterialPrepareResult<StagedMaterial> {
        val name = sanitizeMaterialName(subject?.takeIf { it.isNotBlank() }, "分享文本.txt")
        return when (val checked = validateTextMaterial(name, text)) {
            is MaterialPrepareResult.Ready -> MaterialPrepareResult.Ready(
                StagedMaterial.Text(checked.value.name, checked.value.text, checked.value.codePoints),
            )
            is MaterialPrepareResult.Error -> checked
        }
    }

    fun prepareFromUri(
        context: Context,
        uri: Uri,
        mimeHint: String? = null,
    ): MaterialPrepareResult<StagedMaterial> {
        val resolver = context.applicationContext.contentResolver
        val (displayName, reportedSize) = queryDisplayMeta(context, uri)
        val rawMime = resolver.getType(uri) ?: mimeHint
        val mime = classifyMaterialMime(rawMime, displayName)
        return when {
            mime == "text/plain" -> prepareTextUri(context, uri, displayName, reportedSize)
            mime.startsWith("image/") -> prepareImageUri(context, uri, displayName, mime, reportedSize)
            mime == "application/pdf" -> preparePdfUri(context, uri, displayName, reportedSize)
            else -> MaterialPrepareResult.Error(
                "不支持的材料类型（${rawMime ?: "未知"}）。目前支持图片（JPEG/PNG）、纯文本（≤ $MAX_TEXT_MATERIAL_CODE_POINTS 字符）与 PDF（≤ $MAX_PDF_MATERIAL_PAGES 页、≤ 5 MiB）。",
            )
        }
    }

    private fun queryDisplayMeta(context: Context, uri: Uri): Pair<String?, Long?> {
        var name: String? = null
        var size: Long? = null
        runCatching {
            context.applicationContext.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) name = cursor.getString(nameIdx)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                }
            }
        }
        if (name.isNullOrBlank()) {
            name = uri.lastPathSegment?.substringAfterLast('/')
        }
        return name to size
    }

    private fun prepareTextUri(
        context: Context,
        uri: Uri,
        displayName: String?,
        reportedSize: Long?,
    ): MaterialPrepareResult<StagedMaterial> {
        if (reportedSize != null && reportedSize > MAX_RAW_TEXT_INPUT_BYTES) {
            return MaterialPrepareResult.Error("文本文件过大，超出 $MAX_TEXT_MATERIAL_CODE_POINTS 字符限制，请精简后再试。")
        }
        val bytes = try {
            val stream = context.applicationContext.contentResolver.openInputStream(uri)
                ?: return MaterialPrepareResult.Error("无法读取所选文本文件，请重新授权或重试。")
            stream.use { readBoundedBytes(it, MAX_RAW_TEXT_INPUT_BYTES) }
        } catch (_: SecurityException) {
            return MaterialPrepareResult.Error("没有权限读取该文本文件，请重新选择。")
        } catch (_: Exception) {
            return MaterialPrepareResult.Error("读取文本文件失败，请重试。")
        } ?: return MaterialPrepareResult.Error("文本文件过大，超出 $MAX_TEXT_MATERIAL_CODE_POINTS 字符限制，请精简后再试。")

        return when (val checked = validateTextBytes(displayName, bytes)) {
            is MaterialPrepareResult.Ready -> MaterialPrepareResult.Ready(
                StagedMaterial.Text(checked.value.name, checked.value.text, checked.value.codePoints),
            )
            is MaterialPrepareResult.Error -> checked
        }
    }

    private fun prepareImageUri(
        context: Context,
        uri: Uri,
        displayName: String?,
        mime: String,
        reportedSize: Long?,
    ): MaterialPrepareResult<StagedMaterial> {
        if (reportedSize != null && reportedSize > MAX_RAW_IMAGE_INPUT_BYTES) {
            return MaterialPrepareResult.Error("原图文件过大（超过 20 MiB），请裁剪或压缩后再试。")
        }
        val rawBytes = try {
            val stream = context.applicationContext.contentResolver.openInputStream(uri)
                ?: return MaterialPrepareResult.Error("无法读取所选图片，请重试。")
            stream.use { readBoundedBytes(it, MAX_RAW_IMAGE_INPUT_BYTES) }
        } catch (_: SecurityException) {
            return MaterialPrepareResult.Error("没有权限读取该图片，请重新选择。")
        } catch (_: Exception) {
            return MaterialPrepareResult.Error("读取图片失败，请重试。")
        } ?: return MaterialPrepareResult.Error("原图文件过大（超过 20 MiB），请裁剪或压缩后再试。")

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
        val rawW = bounds.outWidth
        val rawH = bounds.outHeight
        if (rawW <= 0 || rawH <= 0) {
            return MaterialPrepareResult.Error("无法识别该图片，文件可能已损坏或格式不受支持。")
        }
        if (rawW > MAX_RAW_DECODE_DIMENSION || rawH > MAX_RAW_DECODE_DIMENSION ||
            rawW.toLong() * rawH.toLong() > MAX_RAW_DECODE_PIXELS
        ) {
            return MaterialPrepareResult.Error("图片分辨率过高（${rawW}×${rawH}），请先裁剪后再试。")
        }

        val detectedMime = classifyMaterialMime(bounds.outMimeType ?: mime, displayName)
        val safeName = sanitizeMaterialName(displayName, if (detectedMime == "image/png") "图片.png" else "图片.jpg")

        // Fast path: already valid JPEG/PNG within size, dimension, and pixel caps.
        if (validateImageSpec(rawW, rawH, rawBytes.size, detectedMime) == null) {
            val encoded = Base64.encodeToString(rawBytes, Base64.NO_WRAP)
            if (encoded.length <= MAX_IMAGE_MATERIAL_BASE64_LENGTH) {
                return MaterialPrepareResult.Ready(
                    StagedMaterial.Image(
                        name = safeName,
                        mime = detectedMime,
                        width = rawW,
                        height = rawH,
                        byteSize = rawBytes.size,
                        base64Data = encoded,
                        previewBytes = rawBytes,
                    ),
                )
            }
        }

        // Otherwise decode safely with downsampling and compress to JPEG within 512 KiB / 4096 / 4M px.
        val sample = computeDecodeSampleSize(rawW, rawH, reqMaxDim = 2048)
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts)
            ?: return MaterialPrepareResult.Error("图片解码失败，可能已损坏。")
        return try {
            val encoded = encodeBitmapWithinLimit(decoded)
                ?: return MaterialPrepareResult.Error("图片压缩后仍超过 512 KiB 限制，请裁剪后再试。")
            val (outBytes, outW, outH) = encoded
            val base64 = Base64.encodeToString(outBytes, Base64.NO_WRAP)
            if (base64.length > MAX_IMAGE_MATERIAL_BASE64_LENGTH) {
                return MaterialPrepareResult.Error("图片编码后超过大小限制，请裁剪后再试。")
            }
            MaterialPrepareResult.Ready(
                StagedMaterial.Image(
                    name = safeName,
                    mime = "image/jpeg",
                    width = outW,
                    height = outH,
                    byteSize = outBytes.size,
                    base64Data = base64,
                    previewBytes = outBytes,
                ),
            )
        } finally {
            decoded.recycle()
        }
    }

    private fun preparePdfUri(
        context: Context,
        uri: Uri,
        displayName: String?,
        reportedSize: Long?,
    ): MaterialPrepareResult<StagedMaterial> {
        if (reportedSize != null && reportedSize > MAX_PDF_MATERIAL_BYTES) {
            return MaterialPrepareResult.Error("PDF 文件超过 5 MiB 限制（当前 ${formatByteSize(reportedSize)}），请压缩后再试。")
        }
        val dir = stagingDir(context)
        if (!dir.exists()) dir.mkdirs()
        val tempFile = File(dir, "pdf-${UUID.randomUUID()}.pdf")
        val copiedBytes = try {
            val stream = context.applicationContext.contentResolver.openInputStream(uri)
            if (stream == null) {
                tempFile.delete()
                return MaterialPrepareResult.Error("无法读取所选 PDF 文件，请重试。")
            }
            stream.use { copyBoundedToFile(it, tempFile, MAX_PDF_MATERIAL_BYTES) }
        } catch (_: SecurityException) {
            tempFile.delete()
            return MaterialPrepareResult.Error("没有权限读取该 PDF 文件，请重新选择。")
        } catch (_: Exception) {
            tempFile.delete()
            return MaterialPrepareResult.Error("读取 PDF 文件失败，请重试。")
        }
        if (copiedBytes == null || copiedBytes <= 0L) {
            tempFile.delete()
            return MaterialPrepareResult.Error("PDF 文件为空或超过 5 MiB 限制，请检查后再试。")
        }

        val pageCount = try {
            ParcelFileDescriptor.open(tempFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer -> renderer.pageCount }
            }
        } catch (_: SecurityException) {
            tempFile.delete()
            return MaterialPrepareResult.Error("该 PDF 已加密或受密码保护，暂无法本地预览。")
        } catch (_: Exception) {
            tempFile.delete()
            return MaterialPrepareResult.Error("PDF 无法识别或文件已损坏。")
        }

        if (pageCount <= 0) {
            tempFile.delete()
            return MaterialPrepareResult.Error("PDF 没有可预览的页面。")
        }
        if (pageCount > MAX_PDF_MATERIAL_PAGES) {
            tempFile.delete()
            return MaterialPrepareResult.Error("PDF 共 $pageCount 页，超出最多 $MAX_PDF_MATERIAL_PAGES 页的限制，请拆分后再试。")
        }

        val safeName = sanitizeMaterialName(displayName, "文档.pdf")
        return when (val rendered = renderPdfPage(tempFile, 0)) {
            is MaterialPrepareResult.Ready -> MaterialPrepareResult.Ready(
                StagedMaterial.Pdf(
                    name = safeName,
                    tempFile = tempFile,
                    fileBytes = copiedBytes,
                    pageCount = pageCount,
                    selectedPageIndex = 0,
                    renderedPage = rendered.value,
                ),
            )
            is MaterialPrepareResult.Error -> {
                tempFile.delete()
                rendered
            }
        }
    }

    fun renderPdfPage(pdfFile: File, pageIndex: Int): MaterialPrepareResult<RenderedPdfPage> {
        if (!pdfFile.exists()) {
            return MaterialPrepareResult.Error("PDF 临时预览文件已失效，请重新选择。")
        }
        return try {
            ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    if (pageIndex !in 0 until renderer.pageCount) {
                        return MaterialPrepareResult.Error("所选页码超出 PDF 页数范围。")
                    }
                    renderer.openPage(pageIndex).use { page ->
                        val rawW = page.width.coerceAtLeast(1)
                        val rawH = page.height.coerceAtLeast(1)
                        val scale = PDF_RENDER_TARGET_MAX_DIM.toDouble() / max(rawW, rawH).toDouble()
                        val targetRawW = max(1, floor(rawW * min(scale, 2.5)).toInt())
                        val targetRawH = max(1, floor(rawH * min(scale, 2.5)).toInt())
                        val (w, h) = computeTargetImageSize(targetRawW, targetRawH)
                        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        try {
                            Canvas(bitmap).drawColor(Color.WHITE)
                            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            val encoded = encodeBitmapWithinLimit(bitmap)
                                ?: return MaterialPrepareResult.Error("该 PDF 页面内容过密，转图后超过 512 KiB 限制。")
                            val (bytes, outW, outH) = encoded
                            val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                            if (base64.length > MAX_IMAGE_MATERIAL_BASE64_LENGTH) {
                                return MaterialPrepareResult.Error("该 PDF 页面转图后超过大小限制。")
                            }
                            MaterialPrepareResult.Ready(
                                RenderedPdfPage(
                                    pageIndex = pageIndex,
                                    mime = "image/jpeg",
                                    width = outW,
                                    height = outH,
                                    byteSize = bytes.size,
                                    base64Data = base64,
                                    previewBytes = bytes,
                                ),
                            )
                        } finally {
                            bitmap.recycle()
                        }
                    }
                }
            }
        } catch (_: Exception) {
            MaterialPrepareResult.Error("渲染第 ${pageIndex + 1} 页失败，请重试或换一页。")
        }
    }

    private fun encodeBitmapWithinLimit(source: Bitmap): Triple<ByteArray, Int, Int>? {
        val (initialW, initialH) = computeTargetImageSize(source.width, source.height)
        var current: Bitmap = if (initialW != source.width || initialH != source.height) {
            Bitmap.createScaledBitmap(source, initialW, initialH, true)
        } else {
            source
        }
        val qualities = intArrayOf(86, 76, 66, 56, 46)
        try {
            repeat(5) { step ->
                val outW = current.width
                val outH = current.height
                for (q in qualities) {
                    val baos = ByteArrayOutputStream()
                    // Composite onto white so transparent PNGs encode cleanly as JPEG.
                    val flattened = flattenToOpaqueRgb(current)
                    try {
                        flattened.compress(Bitmap.CompressFormat.JPEG, q, baos)
                    } finally {
                        if (flattened !== current) flattened.recycle()
                    }
                    val bytes = baos.toByteArray()
                    if (validateImageSpec(outW, outH, bytes.size, "image/jpeg") == null) {
                        return Triple(bytes, outW, outH)
                    }
                }
                if (step < 4) {
                    val nextW = max(160, (outW * 0.78).toInt())
                    val nextH = max(160, (outH * 0.78).toInt())
                    if (nextW == outW && nextH == outH) return null
                    val next = Bitmap.createScaledBitmap(current, nextW, nextH, true)
                    if (current !== source) current.recycle()
                    current = next
                }
            }
            return null
        } finally {
            if (current !== source) current.recycle()
        }
    }

    private fun flattenToOpaqueRgb(bitmap: Bitmap): Bitmap {
        if (!bitmap.hasAlpha()) return bitmap
        val copy = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(copy)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(bitmap, 0f, 0f, null)
        return copy
    }
}
