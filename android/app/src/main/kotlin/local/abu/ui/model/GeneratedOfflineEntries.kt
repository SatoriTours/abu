package local.abu.ui.model

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlinx.serialization.json.*
import local.abu.data.GeneratedApp
import local.abu.data.validGeneratedAppId

// Only native labels and version metadata; bundles and documents stay in GeneratedCache.
internal class GeneratedOfflineEntries(private val path: File) {
    private val json = Json
    private val identityKey = Regex("[a-f0-9]{64}")

    @Synchronized fun load(identity: String): List<GeneratedApp> =
        read().get(identity)?.let(::decode).orEmpty()

    @Synchronized fun save(identity: String, app: GeneratedApp): List<GeneratedApp> {
        require(identityKey.matches(identity))
        val all = read().filterKeys { it != identity }.toList().takeLast(3)
        val next = (load(identity).filterNot { it.id == app.id } + app).takeLast(15)
        val encoded = buildJsonObject {
            all.forEach { (id,data) -> put(id,data) }
            putJsonArray(identity) {
                next.forEach { row ->
                    addJsonObject {
                        put("id",row.id); put("name",row.name); put("version",row.currentVersion); put("revision",row.revision)
                        putJsonArray("versions") { row.versions.forEach { add(it) } }
                    }
                }
            }
        }
        writeAtomically(encoded.toString().encodeToByteArray())
        return next
    }

    @Synchronized fun clearIdentity(identity: String) {
        if (!identityKey.matches(identity)) return
        val remaining = read().filterKeys { it != identity }
        if (remaining.isEmpty()) {
            path.delete()
            return
        }
        val encoded = buildJsonObject {
            remaining.forEach { (id, data) -> put(id, data) }
        }
        writeAtomically(encoded.toString().encodeToByteArray())
    }

    private fun writeAtomically(bytes: ByteArray) {
        val parent = checkNotNull(path.parentFile)
        parent.mkdirs()
        val tmp = File.createTempFile("offline-entries-", ".tmp", parent)
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            Files.move(tmp.toPath(), path.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
    }

    private fun read(): Map<String,JsonElement> = try {
        if (!path.isFile || path.length() !in 1L..131_072L) return emptyMap()
        path.inputStream().use { stream ->
            val bytes = ByteArray(131_073)
            var length = 0
            while (length < bytes.size) {
                val n = stream.read(bytes,length,bytes.size - length)
                if (n == -1) break
                length += n
            }
            require(length <= 131_072)
            json.parseToJsonElement(bytes.decodeToString(endIndex = length, throwOnInvalidSequence = true)).jsonObject
                .filterKeys { identityKey.matches(it) }.also { require(it.size <= 4) }
        }
    } catch (_: Exception) { emptyMap() }

    private fun decode(raw: JsonElement): List<GeneratedApp> = try {
        raw.jsonArray.also { require(it.size <= 15) }.map { node ->
            val item = node.jsonObject
            val id = item.getValue("id").jsonPrimitive.content.also { require(validGeneratedAppId(it)) }
            val name = item.getValue("name").jsonPrimitive.content
            require(name.length in 1..160)
            val version = item.getValue("version").jsonPrimitive.int
            val available = item.getValue("versions").jsonArray.map { it.jsonPrimitive.int }
            val revision = item.getValue("revision").jsonPrimitive.long
            require(available.size in 1..16 && available == (1..available.size).toList() &&
                version in available && revision >= available.size)
            GeneratedApp(id,name,version,revision,available)
        }.also { require(it.distinctBy { app -> app.id }.size == it.size) }
    } catch (_: Exception) { emptyList() }
}
