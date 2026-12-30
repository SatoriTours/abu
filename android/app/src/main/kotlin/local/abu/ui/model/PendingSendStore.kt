package local.abu.ui.model

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

internal data class PendingSend(
    val id: String,
    val text: String,
    val draftRevision: String = "",
    val quoteId: String = "",
    val reminder: Boolean = false,
    val attachment: String = "",
    val askBot: String = "",
    val askTarget: String = "",
    val routingRevision: String = "",
)

// The server exposes a verified username for accounts, but only a bearer token for dev mode.
// Hash the tagged identity and server together; neither credentials nor addresses enter paths.
internal class PendingSendStore(root: File, server: String, username: String, token: String) {
    val ownerKey = digest(server + "\u0000" + if (username.isEmpty()) "dev:$token" else "account:$username")
    private val directory = File(root, ownerKey)

    private fun slot(bot: String, session: String) = File(File(directory, digest(bot)), digest(session))

    fun read(bot: String, session: String): PendingSend? {
        val file = slot(bot, session)
        if (Files.notExists(file.toPath())) return null
        return DataInputStream(file.inputStream().buffered()).use { input ->
            val id = input.readUTF()
            val text = input.readUTF()
            val rev = input.readUTF()
            val marker = input.read()
            val quoteId: String
            val reminder: Boolean
            var attachment = ""
            var askBot = ""
            var askTarget = ""
            var routingRevision = ""
            when (marker) {
                -1 -> {
                    quoteId = ""
                    reminder = false
                }
                1, 2, 3, 4 -> {
                    quoteId = input.readUTF()
                    reminder = input.readBoolean()
                    if (marker >= 2) { attachment = input.readUTF(); askBot = input.readUTF() }
                    if (marker >= 3) askTarget = input.readUTF()
                    if (marker == 4) routingRevision = input.readUTF()
                    if (input.read() != -1) throw IOException("Invalid pending record")
                }
                else -> throw IOException("Invalid pending record")
            }
            val ticket = PendingSend(id, text, rev, quoteId, reminder, attachment, askBot, askTarget, routingRevision)
            if (ticket.id.isBlank() || ticket.text.isBlank() && ticket.attachment.isBlank()) throw IOException("Invalid pending record")
            ticket
        }
    }

    // Main-thread only. Never let a stale screen replace or clear a later send's slot.
    fun replace(bot: String, session: String, expected: PendingSend?, next: PendingSend?) {
        if (read(bot, session) != expected) throw IOException("Pending record changed")
        val file = slot(bot, session)
        if (next == null) {
            Files.delete(file.toPath())
            return
        }
        val parent = file.parentFile!!
        Files.createDirectories(parent.toPath())
        val temp = File.createTempFile("send-", ".tmp", parent)
        try {
            FileOutputStream(temp).use { fileOut ->
                val out = DataOutputStream(fileOut.buffered())
                out.writeUTF(next.id)
                out.writeUTF(next.text)
                out.writeUTF(next.draftRevision)
                val material = next.attachment.isNotEmpty() || next.askBot.isNotEmpty()
                if (next.routingRevision.isNotEmpty()) {
                    out.write(4)
                    out.writeUTF(next.quoteId)
                    out.writeBoolean(next.reminder)
                    out.writeUTF(next.attachment)
                    out.writeUTF(next.askBot)
                    out.writeUTF(next.askTarget)
                    out.writeUTF(next.routingRevision)
                } else if (material || next.quoteId.isNotEmpty() || next.reminder) {
                    out.write(if (next.askTarget.isNotEmpty()) 3 else if (material) 2 else 1)
                    out.writeUTF(next.quoteId)
                    out.writeBoolean(next.reminder)
                    if (material) { out.writeUTF(next.attachment); out.writeUTF(next.askBot) }
                    if (next.askTarget.isNotEmpty()) out.writeUTF(next.askTarget)
                }
                out.flush()
                fileOut.fd.sync()
            }
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } finally {
            temp.delete()
        }
    }

    fun removeSession(bot: String, session: String) { Files.deleteIfExists(slot(bot, session).toPath()) }

    fun removeBot(bot: String) {
        if (!File(directory, digest(bot)).deleteRecursively()) throw IOException("Cannot remove pending records")
    }

    fun clearAll() {
        directory.deleteRecursively()
    }

    private fun digest(value: String) = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}

/**
 * Removes locatable per-identity pending chat, memory, and collaboration directories under
 * `noBackupFilesDir` without touching any other user's or server's local records.
 */
internal fun purgeAccountPendingStores(
    noBackupFilesDir: File,
    serverUrl: String,
    username: String,
    token: String,
) {
    if (serverUrl.isBlank() || (username.isBlank() && token.isBlank())) return
    listOf("chat-pending", "memory-pending", "collaboration-pending", "task-pending", "generated-repair-pending").forEach { dirName ->
        runCatching {
            PendingSendStore(noBackupFilesDir.resolve(dirName), serverUrl, username, token).clearAll()
        }
    }
}
