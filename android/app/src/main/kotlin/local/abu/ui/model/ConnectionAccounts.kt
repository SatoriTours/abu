package local.abu.ui.model

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import local.abu.data.isValidSessionToken
import local.abu.data.normalizeAuthUsername
import local.abu.data.normalizeServerBaseUrl
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * One saved server + account pair. The token is bound to this exact canonical origin and account,
 * so switching between saved entries never reuses a credential across servers or members.
 */
internal data class SavedConnection(
    val serverUrl: String,
    val token: String = "",
    val username: String = "",
    val authMode: AuthMode = AuthMode.ACCOUNT,
) {
    val accountKey: String get() = accountKeyOf(serverUrl, username, authMode)

    val origin: String get() = canonicalServerOrigin(serverUrl)

    val displayName: String get() = username.ifBlank { "开发凭证" }

    val isUsable: Boolean
        get() = token.isNotBlank() && isValidSessionToken(token) && origin.isNotEmpty() &&
            when (authMode) {
                AuthMode.ACCOUNT -> normalizeAuthUsername(username) != null
                AuthMode.DEV_TOKEN -> username.isEmpty() && token.length >= 32
                AuthMode.NONE -> false
            }

    override fun toString(): String =
        "SavedConnection(serverUrl=" + serverUrl + ", username=" + username +
            ", authMode=" + authMode + ", hasToken=" + token.isNotBlank() + ")"
}

/** Canonical origin used for per-connection scoping. Cleartext is always allowed for identity. */
internal fun canonicalServerOrigin(serverUrl: String): String =
    (normalizeServerBaseUrl(serverUrl, allowCleartext = true) ?: "").lowercase()

/**
 * Stable per-account key: canonical origin + account identity (or the legacy dev-token slot).
 * The same account on the same origin keeps its identity across token refreshes.
 */
internal fun accountKeyOf(serverUrl: String, username: String, authMode: AuthMode): String {
    val origin = canonicalServerOrigin(serverUrl)
    val identity = if (authMode == AuthMode.ACCOUNT) {
        (normalizeAuthUsername(username) ?: username.trim()).lowercase()
    } else {
        ""
    }
    // The mode is part of the key, so a family member literally named "dev-token" can never
    // collide with the developer credential slot on the same origin.
    return origin + "|" + authMode.wire + "|" + identity
}

/** Key format used before the mode segment existed; only read for one-time migration. */
internal fun legacyAccountKeyOf(serverUrl: String, username: String, authMode: AuthMode): String {
    val origin = canonicalServerOrigin(serverUrl)
    val identity = if (authMode == AuthMode.ACCOUNT) {
        (normalizeAuthUsername(username) ?: username.trim()).lowercase()
    } else {
        "dev-token"
    }
    return origin + "|" + identity
}

/** Derives the historical key from a current key for local-data migration. */
internal fun legacyAccountKeyOfKey(accountKey: String): String {
    val parts = accountKey.split("|")
    if (parts.size != 3) return accountKey
    val origin = parts[0]
    val mode = parts[1]
    val identity = parts[2]
    return origin + "|" + if (mode == AuthMode.ACCOUNT.wire) identity else "dev-token"
}

/**
 * Converts the legacy single-connection record into the multi-connection form. Returns null when
 * the stored record is unusable, so a broken legacy entry never blocks a fresh login.
 */
internal fun savedConnectionFromLegacy(stored: StoredConnection?): SavedConnection? {
    if (stored == null || stored.token.isBlank()) return null
    return SavedConnection(
        serverUrl = canonicalServerOrigin(stored.serverUrl),
        token = stored.token,
        username = stored.username,
        authMode = stored.authMode,
    ).takeIf { it.isUsable }
}

internal interface SavedConnectionsStorage {
    val incomplete: Boolean get() = false
    val maySeed: Boolean get() = !incomplete
    fun forget(key: String, remaining: List<SavedConnection>): Boolean = saveAll(remaining)
    fun loadAll(): List<SavedConnection>
    fun saveAll(connections: List<SavedConnection>): Boolean
    fun loadActiveKey(): String?
    fun saveActiveKey(key: String?): Boolean
}

internal class InMemorySavedConnectionsStorage(
    initial: List<SavedConnection> = emptyList(),
    initialActiveKey: String? = null,
) : SavedConnectionsStorage {
    private var connections = initial
    private var activeKey = initialActiveKey

    override fun loadAll(): List<SavedConnection> = connections
    override fun saveAll(connections: List<SavedConnection>): Boolean {
        this.connections = connections
        return true
    }

    override fun loadActiveKey(): String? = activeKey
    override fun saveActiveKey(key: String?): Boolean {
        activeKey = key
        return true
    }
}

/**
 * Persists saved connections in private preferences. Tokens stay AES-GCM encrypted with an
 * AndroidKeyStore key; credentials are never written in plaintext. The legacy single-connection
 * record is migrated once and left untouched so downgrades keep working.
 */
internal class AndroidSavedConnectionsStorage(
    private val prefs: SharedPreferences,
    private val legacy: ConnectionStorage,
    private val key: (create: Boolean) -> SecretKey?,
) : SavedConnectionsStorage {
    constructor(context: Context, legacy: ConnectionStorage = AndroidConnectionStorage(context)) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE), legacy, ::keystoreKey,
    )

    override var incomplete = false
        private set
    override val maySeed: Boolean get() = !incomplete && loadedRows == null && excluded.isEmpty()
    private var loadedRows: String? = null
    private var excluded = emptySet<String>()

    override fun loadAll(): List<SavedConnection> {
        migrateLegacyIfNeeded()
        loadedRows = prefs.getString(KEY_CONNECTIONS, null)
        excluded = prefs.getStringSet(KEY_EXCLUDED, null).orEmpty().toSet()
        val raw = loadedRows.orEmpty()
        val rows = if (raw.isEmpty()) emptyList() else raw.split('\n').map(::decodeRow)
        val byKey = rows.filterNotNull().groupBy { it.accountKey }
        // A missing or duplicate identity makes the snapshot unsafe to write back.
        incomplete = legacy.unreadable || rows.size != byKey.size
        return byKey.filterKeys { it !in excluded }.values.mapNotNull { it.singleOrNull() }
    }

    override fun saveAll(connections: List<SavedConnection>): Boolean {
        // Never replace a partial or stale snapshot, even during an automatic session restore.
        if (incomplete || loadedRows != prefs.getString(KEY_CONNECTIONS, null) ||
            excluded != prefs.getStringSet(KEY_EXCLUDED, null).orEmpty()
        ) return false
        val encoded = encode(connections) ?: return false
        val saved = prefs.edit().putString(KEY_CONNECTIONS, encoded).putBoolean(KEY_INITIALIZED, true)
            .remove(KEY_EXCLUDED).commit()
        if (!saved) return false
        loadedRows = encoded
        excluded = emptySet()
        return true
    }

    override fun forget(key: String, remaining: List<SavedConnection>): Boolean {
        if (saveAll(remaining)) return true
        // Logout/401 must survive a temporary keystore outage. Do not infer ownership
        // from a broken row or decrypt it with another key. Filter only after a valid read.
        val next = prefs.getStringSet(KEY_EXCLUDED, null).orEmpty() + key
        if (!prefs.edit().putStringSet(KEY_EXCLUDED, next).commit()) return false
        excluded = next
        incomplete = true
        return true
    }

    override fun loadActiveKey(): String? = prefs.getString(KEY_ACTIVE, null)

    override fun saveActiveKey(key: String?): Boolean {
        val editor = prefs.edit().putBoolean(KEY_INITIALIZED, true)
        if (key.isNullOrBlank()) editor.remove(KEY_ACTIVE) else editor.putString(KEY_ACTIVE, key)
        return editor.commit()
    }

    private fun migrateLegacyIfNeeded() {
        if (prefs.contains(KEY_CONNECTIONS) || prefs.getBoolean(KEY_INITIALIZED, false)) return
        if (legacy.unreadable) return
        val migrated = savedConnectionFromLegacy(runCatching { legacy.load() }.getOrElse { return })
        if (legacy.unreadable) return
        val editor = prefs.edit().putBoolean(KEY_INITIALIZED, true)
        if (migrated != null) {
            val encoded = encode(listOf(migrated)) ?: return
            editor.putString(KEY_CONNECTIONS, encoded)
            editor.putString(KEY_ACTIVE, migrated.accountKey)
        }
        editor.commit()
    }

    private fun encode(connections: List<SavedConnection>): String? {
        // A last-row logout must also respect a key that disappeared after load.
        val secret = key(loadedRows.isNullOrEmpty()) ?: return null
        val lines = mutableListOf<String>()
        for (connection in connections) {
            val normalized = normalize(connection) ?: return null
            val encrypted = encrypt(normalized.token, secret) ?: return null
            lines += listOf(
                normalized.serverUrl,
                normalized.username,
                normalized.authMode.wire,
                encrypted.first,
                encrypted.second,
            ).joinToString(SEPARATOR) { URLEncoder.encode(it, CHARSET) }
        }
        return lines.joinToString("\n")
    }

    private fun decodeRow(line: String): SavedConnection? = runCatching {
        val parts = line.split(SEPARATOR)
        if (parts.size != FIELD_COUNT) return null
        // The original writer form-encoded *every* column, including Base64 +, / and =.
        val (server, user, mode, ciphertext, iv) = parts.map { URLDecoder.decode(it, CHARSET) }
        if (server != server.trim() || user != user.trim()) return null
        val authMode = AuthMode.fromWire(mode) ?: return null
        val token = decrypt(ciphertext, iv) ?: return null
        normalize(SavedConnection(server, token, user, authMode))
    }.getOrNull()

    private fun normalize(connection: SavedConnection): SavedConnection? {
        if (!connection.isUsable) return null
        val username = if (connection.authMode == AuthMode.ACCOUNT) {
            normalizeAuthUsername(connection.username) ?: return null
        } else ""
        return SavedConnection(
            serverUrl = canonicalServerOrigin(connection.serverUrl),
            token = connection.token.trim(),
            username = username,
            authMode = connection.authMode,
        )
    }

    private fun encrypt(plaintext: String, key: SecretKey): Pair<String, String>? = runCatching {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val encrypted = cipher.doFinal(plaintext.encodeToByteArray())
        Base64.getEncoder().encodeToString(encrypted) to Base64.getEncoder().encodeToString(cipher.iv)
    }.getOrNull()

    private fun decrypt(ciphertext: String, ivText: String): String? = runCatching {
        val iv = Base64.getDecoder().decode(ivText)
        val bytes = Base64.getDecoder().decode(ciphertext)
        // java.util.Base64 also accepts truncated padding; the writer always includes it.
        if (iv.size != 12 || Base64.getEncoder().encodeToString(bytes) != ciphertext) return null
        val key = key(false) ?: return null
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        cipher.doFinal(bytes).decodeToString(throwOnInvalidSequence = true)
    }.getOrNull()

    private companion object {
        private fun keystoreKey(create: Boolean): SecretKey? = runCatching {
            val store = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            (store.getKey(KEY_ALIAS, null) as? SecretKey) ?: run {
                if (!create) return null
                val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
                val spec = KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
                generator.init(spec)
                generator.generateKey()
            }
        }.getOrNull()

        const val PREFS_NAME = "abu_connections"
        const val KEY_CONNECTIONS = "connections"
        const val KEY_ACTIVE = "active_key"
        const val KEY_INITIALIZED = "initialized"
        const val KEY_EXCLUDED = "logged_out_keys"
        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val KEY_ALIAS = "abu_saved_connections_key_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val SEPARATOR = "|"
        const val FIELD_COUNT = 5
        const val CHARSET = "UTF-8"
    }
}

/**
 * Saved server/account list. Each entry keeps its own encrypted token; the active entry is only
 * a pointer, so selecting another connection never overwrites or drops the others.
 */
internal class SavedConnections(
    private val storage: SavedConnectionsStorage,
    initialActive: SavedConnection? = null,
) {
    var connections by mutableStateOf(storage.loadAll().filter { it.isUsable })
        private set
    var storageWarning by mutableStateOf(if (storage.incomplete) STORAGE_WARNING else null)
        private set
    var activeKey by mutableStateOf(resolveInitialActiveKey())
        private set

    private fun resolveInitialActiveKey(): String? {
        val stored = storage.loadActiveKey() ?: return connections.firstOrNull()?.accountKey
        connections.firstOrNull { it.accountKey == stored }?.let { return it.accountKey }
        // A pre-mode pointer is migrated only when exactly one saved identity can own it.
        val legacyMatches = connections.filter {
            legacyAccountKeyOf(it.serverUrl, it.username, it.authMode) == stored
        }
        return if (legacyMatches.size == 1) legacyMatches.single().accountKey
        else connections.firstOrNull()?.accountKey
    }

    /** True when a pre-mode key could belong to more than one saved identity. */
    fun hasAmbiguousLegacyKey(connection: SavedConnection): Boolean {
        val legacy = legacyAccountKeyOf(connection.serverUrl, connection.username, connection.authMode)
        return connections.any {
            it.accountKey != connection.accountKey && legacyAccountKeyOf(it.serverUrl, it.username, it.authMode) == legacy
        }
    }

    init {
        if (initialActive != null && initialActive.isUsable) {
            if (storage.maySeed && connections.isEmpty()) remember(initialActive, activate = true)
            if (storage.incomplete) activeKey = initialActive.accountKey
        }
    }

    val active: SavedConnection?
        get() = activeKey?.let { key -> connections.firstOrNull { it.accountKey == key } }

    /** Inserts or updates one account without touching other servers or members. */
    fun remember(connection: SavedConnection, activate: Boolean = true): Boolean {
        val normalized = if (connection.isUsable) connection else return false
        val existing = connections.indexOfFirst { it.accountKey == normalized.accountKey }
        if (existing >= 0 && connections[existing] == normalized) {
            if (activate && activeKey != normalized.accountKey) select(normalized.accountKey)
            return true
        }
        val next = connections.toMutableList()
        if (existing >= 0) next[existing] = normalized else next += normalized
        val saved = commit(next, if (activate) normalized.accountKey else activeKey)
        // Keep per-account caches scoped to the verified login, not a different saved member.
        if (!saved && activate) activeKey = normalized.accountKey
        return saved
    }

    /** Selects a saved account; returns its credential snapshot or null if it disappeared. */
    fun select(key: String): SavedConnection? {
        val target = connections.firstOrNull { it.accountKey == key } ?: return null
        activeKey = target.accountKey
        if (!storage.incomplete && !storage.saveActiveKey(target.accountKey)) storageWarning = STORAGE_WARNING
        return target
    }

    /** Removes exactly one saved account (logout), keeping all other connections signed in. */
    fun forget(key: String): Boolean {
        val next = connections.filterNot { it.accountKey == key }
        if (next.size == connections.size && !storage.incomplete && key != activeKey) return false
        val nextActive = activeKey?.takeIf { candidate -> candidate != key && next.any { it.accountKey == candidate } }
            ?: next.firstOrNull()?.accountKey
        return commit(next, nextActive, forget = key)
    }

    /** Applies a server-verified username to a temporarily keyed entry without losing its token. */
    fun updateUsername(key: String, username: String): Boolean {
        val index = connections.indexOfFirst { it.accountKey == key }
        if (index < 0) return false
        val current = connections[index]
        if (current.authMode != AuthMode.ACCOUNT) return false
        val normalized = normalizeAuthUsername(username) ?: return false
        if (normalized == current.username) return false
        val updated = current.copy(username = normalized)
        if (connections.any { it.accountKey == updated.accountKey }) return false
        val next = connections.toMutableList().also { it[index] = updated }
        val nextActive = if (activeKey == current.accountKey) updated.accountKey else activeKey
        return commit(next, nextActive)
    }

    fun connectionsFor(serverUrl: String): List<SavedConnection> {
        val origin = canonicalServerOrigin(serverUrl)
        return connections.filter { it.origin == origin }
    }

    private fun commit(next: List<SavedConnection>, nextActive: String?, forget: String? = null): Boolean {
        val saved = if (forget == null) storage.saveAll(next) else storage.forget(forget, next)
        if (!saved || storage.incomplete) storageWarning = STORAGE_WARNING
        if (!saved && forget == null) return false
        connections = next
        activeKey = nextActive?.takeIf { key -> next.any { it.accountKey == key } }
        if (!saved || storage.incomplete) return saved
        if (!storage.saveActiveKey(activeKey)) {
            storageWarning = STORAGE_WARNING
            return false
        }
        return true
    }

    private companion object {
        const val STORAGE_WARNING = "部分已保存连接无法读取或更新。请解锁设备后重启再试；不要清除应用数据。"
    }
}

/** Snapshot of the currently active connection, or null when it cannot be persisted safely. */
internal fun activeSavedConnection(connection: ConnectionPreference): SavedConnection? =
    SavedConnection(
        serverUrl = connection.serverUrl,
        token = connection.token,
        username = connection.username,
        authMode = connection.authMode,
    ).takeIf { it.isUsable }
