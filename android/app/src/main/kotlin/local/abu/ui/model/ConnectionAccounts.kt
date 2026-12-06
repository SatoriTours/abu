package local.abu.ui.model

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import local.abu.data.isValidSessionToken
import local.abu.data.normalizeAuthUsername
import local.abu.data.normalizeServerBaseUrl
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.KeyStore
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
            (authMode == AuthMode.DEV_TOKEN || username.isNotBlank())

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
    context: Context,
    private val legacy: ConnectionStorage = AndroidConnectionStorage(context),
) : SavedConnectionsStorage {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun loadAll(): List<SavedConnection> {
        migrateLegacyIfNeeded()
        val raw = prefs.getString(KEY_CONNECTIONS, null) ?: return emptyList()
        return decode(raw)
    }

    override fun saveAll(connections: List<SavedConnection>): Boolean {
        val encoded = encode(connections) ?: return false
        return prefs.edit().putString(KEY_CONNECTIONS, encoded).putBoolean(KEY_INITIALIZED, true).commit()
    }

    override fun loadActiveKey(): String? = prefs.getString(KEY_ACTIVE, null)

    override fun saveActiveKey(key: String?): Boolean {
        val editor = prefs.edit().putBoolean(KEY_INITIALIZED, true)
        if (key.isNullOrBlank()) editor.remove(KEY_ACTIVE) else editor.putString(KEY_ACTIVE, key)
        return editor.commit()
    }

    private fun migrateLegacyIfNeeded() {
        if (prefs.getBoolean(KEY_INITIALIZED, false)) return
        val migrated = savedConnectionFromLegacy(runCatching { legacy.load() }.getOrNull())
        val encoded = migrated?.let { listOf(it) }?.let(::encode)
        val editor = prefs.edit().putBoolean(KEY_INITIALIZED, true)
        if (encoded != null) {
            editor.putString(KEY_CONNECTIONS, encoded)
            if (migrated != null) editor.putString(KEY_ACTIVE, migrated.accountKey)
        }
        editor.commit()
    }

    private fun encode(connections: List<SavedConnection>): String? {
        val lines = mutableListOf<String>()
        for (connection in connections) {
            val normalized = normalize(connection) ?: continue
            val encrypted = encrypt(normalized.token) ?: return null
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

    private fun decode(raw: String): List<SavedConnection> {
        if (raw.isBlank()) return emptyList()
        return raw.lineSequence().mapNotNull { line ->
            val parts = line.split(SEPARATOR)
            if (parts.size != FIELD_COUNT) return@mapNotNull null
            runCatching {
                val token = decrypt(parts[3], parts[4]) ?: return@mapNotNull null
                normalize(
                    SavedConnection(
                        serverUrl = URLDecoder.decode(parts[0], CHARSET),
                        username = URLDecoder.decode(parts[1], CHARSET),
                        authMode = AuthMode.fromWire(parts[2]) ?: AuthMode.ACCOUNT,
                        token = token,
                    ),
                )
            }.getOrNull()
        }.toList()
    }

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

    private fun getOrCreateKey(): SecretKey? = runCatching {
        val store = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey) ?: run {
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

    private fun encrypt(plaintext: String): Pair<String, String>? = runCatching {
        val key = getOrCreateKey() ?: return null
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val encrypted = cipher.doFinal(plaintext.encodeToByteArray())
        Base64.encodeToString(encrypted, Base64.NO_WRAP) to Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
    }.getOrNull()

    private fun decrypt(ciphertext: String, ivText: String): String? = runCatching {
        val store = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val key = store.getKey(KEY_ALIAS, null) as? SecretKey ?: return null
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            key,
            GCMParameterSpec(128, Base64.decode(ivText, Base64.NO_WRAP)),
        )
        cipher.doFinal(Base64.decode(ciphertext, Base64.NO_WRAP)).decodeToString(throwOnInvalidSequence = true)
    }.getOrNull()

    private companion object {
        const val PREFS_NAME = "abu_connections"
        const val KEY_CONNECTIONS = "connections"
        const val KEY_ACTIVE = "active_key"
        const val KEY_INITIALIZED = "initialized"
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
        return connections.count {
            legacyAccountKeyOf(it.serverUrl, it.username, it.authMode) == legacy
        } > 1
    }

    init {
        if (connections.isEmpty() && initialActive != null && initialActive.isUsable) {
            remember(initialActive, activate = true)
        }
    }

    val active: SavedConnection?
        get() = activeKey?.let { key -> connections.firstOrNull { it.accountKey == key } }

    /** Inserts or updates one account without touching other servers or members. */
    fun remember(connection: SavedConnection, activate: Boolean = true): Boolean {
        val normalized = if (connection.isUsable) connection else return false
        val existing = connections.indexOfFirst { it.accountKey == normalized.accountKey }
        val next = connections.toMutableList()
        if (existing >= 0) next[existing] = normalized else next += normalized
        return commit(next, if (activate) normalized.accountKey else activeKey)
    }

    /** Selects a saved account; returns its credential snapshot or null if it disappeared. */
    fun select(key: String): SavedConnection? {
        val target = connections.firstOrNull { it.accountKey == key } ?: return null
        activeKey = target.accountKey
        storage.saveActiveKey(target.accountKey)
        return target
    }

    /** Removes exactly one saved account (logout), keeping all other connections signed in. */
    fun forget(key: String): Boolean {
        val next = connections.filterNot { it.accountKey == key }
        if (next.size == connections.size) return false
        val nextActive = activeKey?.takeIf { candidate -> candidate != key && next.any { it.accountKey == candidate } }
            ?: next.firstOrNull()?.accountKey
        return commit(next, nextActive)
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

    private fun commit(next: List<SavedConnection>, nextActive: String?): Boolean {
        val saved = storage.saveAll(next)
        connections = next
        activeKey = nextActive?.takeIf { key -> next.any { it.accountKey == key } }
        storage.saveActiveKey(activeKey)
        return saved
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
