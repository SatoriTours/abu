package local.abu.update

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

/**
 * 把 APK 写成“本次请求唯一所有”的临时文件，校验长度与 SHA-256 后由控制器在锁内原子提升。
 *
 * 约束：
 * - 不轮扫、不删除其它临时文件或成品，因此并发的旧下载不可能破坏新下载；
 * - 失败/取消只删自己的临时文件；
 * - 临时文件放在系统分配的应用私有 cache 目录，进程遗留由系统缓存回收；
 * - 命名交给 File.createTempFile，保证同目录内唯一。
 */
class UpdateDownloader(
    private val transport: UpdateTransport,
    private val directory: File,
) {

    /** 一次已校验、尚未提升为成品的下载。 */
    class Staged internal constructor(val file: File, val target: File)

    /**
     * 第一阶段：写自己唯一的临时文件并核对长度与摘要。任何失败都会删掉这个临时文件。
     * 不创建、不删除、不改名任何其它文件。
     */
    fun stage(
        release: UpdateRelease,
        isCancelled: () -> Boolean = { false },
        onProgress: (Int) -> Unit = {},
    ): Staged {
        val temp = createOwnTempFile()
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            val response = transport.open(
                ReleaseLocator.apkUrl(release),
                assetRequest = true,
                maxBytes = UpdateProtocol.MAX_APK_BYTES,
            )
            response.use { stream ->
                if (stream.contentLength >= 0 && stream.contentLength != release.size) {
                    throw UpdateException(UpdateFailure.TRUNCATED, "响应长度与更新信息不一致")
                }
                val buffer = ByteArray(64 * 1024)
                FileOutputStream(temp).use { sink ->
                    while (true) {
                        if (isCancelled()) throw UpdateException(UpdateFailure.CANCELLED, "下载已取消")
                        val read = stream.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > release.size) {
                            throw UpdateException(UpdateFailure.TOO_LARGE, "下载超过声明的 " + release.size + " 字节")
                        }
                        digest.update(buffer, 0, read)
                        sink.write(buffer, 0, read)
                        onProgress(((total * 100) / release.size).toInt().coerceIn(0, 100))
                    }
                }
            }
            // EOF 之后、提升之前再确认一次：取消发生在阻塞的 EOF 读取时也不能产出成品。
            if (isCancelled()) throw UpdateException(UpdateFailure.CANCELLED, "下载已取消")
            if (total != release.size) {
                throw UpdateException(UpdateFailure.TRUNCATED, "实际 " + total + " 字节，声明 " + release.size + " 字节")
            }
            val actual = digest.digest().joinToString("") { byte -> "%02x".format(byte) }
            if (!actual.equals(release.sha256, ignoreCase = true)) {
                throw UpdateException(UpdateFailure.CHECKSUM_MISMATCH, "SHA-256 与更新信息不一致")
            }
            return Staged(temp, File(directory, release.apkName))
        } catch (error: Throwable) {
            temp.delete()
            throw when (error) {
                is UpdateException -> error
                else -> UpdateException(UpdateFailure.STORAGE, "下载更新包失败", error)
            }
        }
    }

    /**
     * 第二阶段：把已校验的临时文件原子改名为成品（同目录 rename，覆盖同名文件）。
     * 调用方必须保证这是当前请求的临时文件。
     */
    fun promote(staged: Staged): File {
        if (!staged.file.isFile) {
            throw UpdateException(UpdateFailure.STORAGE, "更新包临时文件不存在")
        }
        if (!staged.file.renameTo(staged.target)) {
            throw UpdateException(UpdateFailure.STORAGE, "无法保存更新包")
        }
        return staged.target
    }

    /** 只销毁本次请求自己的临时文件；成品与其它请求的文件一概不动。 */
    fun discard(staged: Staged) {
        staged.file.delete()
    }

    private fun createOwnTempFile(): File {
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw UpdateException(UpdateFailure.STORAGE, "无法创建更新缓存目录")
        }
        return try {
            File.createTempFile("abu-update-", ".part", directory)
        } catch (error: IOException) {
            throw UpdateException(UpdateFailure.STORAGE, "无法创建更新临时文件", error)
        }
    }
}
