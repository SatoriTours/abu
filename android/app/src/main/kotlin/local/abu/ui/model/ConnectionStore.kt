package local.abu.ui.model

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import local.abu.data.DEFAULT_SERVER_BASE_URL
import local.abu.data.isValidSessionToken
import local.abu.data.normalizeAuthUsername
import local.abu.data.normalizeServerBaseUrl
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal enum class AuthMode(val wire: String) {
    NONE("none"),
    ACCOUNT("account"),
    DEV_TOKEN("dev_token");

    companion object {
        fun fromWire(value: String?): AuthMode? = entries.firstOrNull { it.wire == value }
    }
}

internal data class StoredConnection(
    val serverUrl: String = DEFAULT_SERVER_BASE_URL,
    val token: String = "",
    val username: String = "",
    val authMode: AuthMode = if (token.isNotBlank()) AuthMode.DEV_TOKEN else AuthMode.NONE,
) {
    override fun toString(): String =
        "StoredConnection(serverUrl=$serverUrl, username=$username, authMode=$authMode, hasToken=${token.isNotBlank()})"
}

internal interface ConnectionStorage {
    val unreadable: Boolean get() = false
    fun load(): StoredConnection
    fun save(connection: StoredConnection): Boolean
    fun clearToken()
}

internal class InMemoryConnectionStorage(
    initial: StoredConnection = StoredConnection(),
) : ConnectionStorage {
    private var current = initial
    override fun load(): StoredConnection = current
    override fun save(connection: StoredConnection): Boolean {
        current = connection
        return true
    }

    override fun clearToken() {
        current = current.copy(token = "", username = "", authMode = AuthMode.NONE)
    }
}

/**
 * Persists the server URL, non-secret account identity metadata, and an AndroidKeyStore AES-GCM
 * encrypted bearer token in private storage. Passwords and invite codes are never persisted.
 * If the keystore entry or ciphertext is unreadable, it fails closed to an empty token instead of
 * falling back to plaintext storage.
 */
internal class AndroidConnectionStorage(private val prefs: SharedPreferences) : ConnectionStorage {
    constructor(context: Context) : this(context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))

    override var unreadable = false
        private set

    override fun load(): StoredConnection {
        unreadable = false
        val savedUrl = prefs.getString(KEY_SERVER_URL, null)?.takeIf { it.isNotBlank() }
        val url = savedUrl ?: DEFAULT_SERVER_BASE_URL
        val rawUsername = prefs.getString(KEY_USERNAME, null).orEmpty()
        val storedUsername = normalizeAuthUsername(rawUsername).orEmpty()
        val wire = prefs.getString(KEY_AUTH_MODE, null)
        val storedMode = AuthMode.fromWire(wire)
        val ciphertext = prefs.getString(KEY_TOKEN_ENC, null)
        val iv = prefs.getString(KEY_TOKEN_IV, null)
        if (ciphertext == null && iv == null) return StoredConnection(serverUrl = url)
        val token = if (ciphertext.isNullOrBlank() || iv.isNullOrBlank()) null else decrypt(ciphertext, iv)
        // The keystore can be temporarily unavailable, including on a background read.
        // Only records predating the mode field may infer the original legacy mode.
        val mode = if (wire == null) {
            if (rawUsername.isEmpty()) AuthMode.DEV_TOKEN else AuthMode.ACCOUNT
        } else storedMode
        val record = if (savedUrl != null && token != null && mode != null) {
            SavedConnection(savedUrl, token, rawUsername, mode)
        } else null
        if (record == null || !record.isUsable) {
            unreadable = true
            return StoredConnection(serverUrl = url)
        }
        if (prefs.getBoolean(KEY_INACTIVE, false)) return StoredConnection(serverUrl = url)
        return StoredConnection(url, record.token, storedUsername, record.authMode)
    }

    override fun save(connection: StoredConnection): Boolean {
        if (unreadable) {
            // A user explicitly changed accounts. Keep the old bytes, but do not
            // silently reactivate the previous login when its key comes back.
            prefs.edit().putBoolean(KEY_INACTIVE, true).commit()
            return false
        }
        val editor = prefs.edit().remove(KEY_INACTIVE).putString(KEY_SERVER_URL, connection.serverUrl)
        if (connection.token.isBlank()) {
            editor
                .remove(KEY_TOKEN_ENC)
                .remove(KEY_TOKEN_IV)
                .remove(KEY_USERNAME)
                .putString(KEY_AUTH_MODE, AuthMode.NONE.wire)
                .apply()
            return true
        }
        val encrypted = encrypt(connection.token) ?: return false
        editor
            .putString(KEY_TOKEN_ENC, encrypted.first)
            .putString(KEY_TOKEN_IV, encrypted.second)
            .putString(KEY_AUTH_MODE, connection.authMode.wire)
        if (connection.authMode == AuthMode.ACCOUNT && connection.username.isNotBlank()) {
            editor.putString(KEY_USERNAME, connection.username)
        } else {
            editor.remove(KEY_USERNAME)
        }
        editor.apply()
        return true
    }

    override fun clearToken() {
        if (unreadable) {
            prefs.edit().putBoolean(KEY_INACTIVE, true).commit()
            return
        }
        prefs.edit()
            .remove(KEY_INACTIVE)
            .remove(KEY_TOKEN_ENC)
            .remove(KEY_TOKEN_IV)
            .remove(KEY_USERNAME)
            .putString(KEY_AUTH_MODE, AuthMode.NONE.wire)
            .apply()
    }

    private fun getOrCreateKey(): SecretKey? = runCatching {
        val store = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey) ?: run {
            if (prefs.contains(KEY_TOKEN_ENC)) return null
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
        val ct = Base64.encodeToString(encrypted, Base64.NO_WRAP)
        val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        ct to iv
    }.getOrNull()

    private fun decrypt(ciphertext: String, ivText: String): String? = runCatching {
        val store = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val key = store.getKey(KEY_ALIAS, null) as? SecretKey ?: return null
        val iv = Base64.decode(ivText, Base64.NO_WRAP)
        val bytes = Base64.decode(ciphertext, Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        cipher.doFinal(bytes).decodeToString(throwOnInvalidSequence = true)
    }.getOrNull()

    private companion object {
        const val PREFS_NAME = "abu_connection"
        const val KEY_SERVER_URL = "server_url"
        const val KEY_INACTIVE = "previous_login_inactive"
        const val KEY_TOKEN_ENC = "token_enc"
        const val KEY_TOKEN_IV = "token_iv"
        const val KEY_USERNAME = "username"
        const val KEY_AUTH_MODE = "auth_mode"
        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val KEY_ALIAS = "abu_connection_token_key_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}

internal sealed interface ConnectionApplyResult {
    data class Applied(
        val serverUrl: String,
        val token: String,
        val persisted: Boolean,
        val username: String = "",
        val authMode: AuthMode = AuthMode.DEV_TOKEN,
    ) : ConnectionApplyResult {
        override fun toString(): String =
            "Applied(serverUrl=$serverUrl, persisted=$persisted, username=$username, authMode=$authMode)"
    }

    data class Invalid(val message: String) : ConnectionApplyResult
}

internal class ConnectionPreference(
    private val storage: ConnectionStorage,
    val allowCleartext: Boolean,
) {
    private val initial = storage.load().let { stored ->
        val origin = normalizeServerBaseUrl(stored.serverUrl, allowCleartext)
        val safeUrl = origin ?: if (allowCleartext) DEFAULT_SERVER_BASE_URL else ""
        val trimmedToken = stored.token.trim()
        val safeMode = when {
            origin == null || trimmedToken.isEmpty() -> AuthMode.NONE
            stored.authMode == AuthMode.ACCOUNT && isValidSessionToken(trimmedToken) -> AuthMode.ACCOUNT
            stored.authMode == AuthMode.DEV_TOKEN && trimmedToken.length >= 32 && isValidSessionToken(trimmedToken) -> AuthMode.DEV_TOKEN
            else -> AuthMode.NONE
        }
        val safeToken = if (safeMode != AuthMode.NONE) trimmedToken else ""
        val safeUser = if (safeMode == AuthMode.ACCOUNT) {
            normalizeAuthUsername(stored.username).orEmpty()
        } else ""
        StoredConnection(serverUrl = safeUrl, token = safeToken, username = safeUser, authMode = safeMode)
    }

    var serverUrl by mutableStateOf(initial.serverUrl)
        private set
    var token by mutableStateOf(initial.token)
        private set
    var username by mutableStateOf(initial.username)
        private set
    var authMode by mutableStateOf(initial.authMode)
        private set
    var persisted by mutableStateOf(initial.token.isNotEmpty())
        private set

    /** Legacy developer-token path retained for compatibility. */
    fun apply(rawUrl: String, rawToken: String): ConnectionApplyResult {
        val normalizedUrl = normalizeServerBaseUrl(rawUrl, allowCleartext)
            ?: return ConnectionApplyResult.Invalid(invalidServerUrlMessage(allowCleartext))
        val trimmedToken = rawToken.trim()
        if (trimmedToken.length < 32 || !isValidSessionToken(trimmedToken)) {
            return ConnectionApplyResult.Invalid("访问令牌长度至少需要 32 个字符")
        }
        val saved = storage.save(StoredConnection(normalizedUrl, trimmedToken, "", AuthMode.DEV_TOKEN))
        serverUrl = normalizedUrl
        token = trimmedToken
        username = ""
        authMode = AuthMode.DEV_TOKEN
        persisted = saved
        return ConnectionApplyResult.Applied(normalizedUrl, trimmedToken, saved, "", AuthMode.DEV_TOKEN)
    }

    /** Persists a family account session issued by `/api/auth/login` or `/api/auth/register`. */
    fun applyAccountSession(rawUrl: String, sessionToken: String, accountUsername: String): ConnectionApplyResult {
        val normalizedUrl = normalizeServerBaseUrl(rawUrl, allowCleartext)
            ?: return ConnectionApplyResult.Invalid(invalidServerUrlMessage(allowCleartext))
        val normalizedUser = normalizeAuthUsername(accountUsername)
            ?: return ConnectionApplyResult.Invalid("服务器返回了无效的账号名")
        val trimmedToken = sessionToken.trim()
        if (!isValidSessionToken(trimmedToken)) {
            return ConnectionApplyResult.Invalid("服务器返回了无效的会话凭证")
        }
        val saved = storage.save(StoredConnection(normalizedUrl, trimmedToken, normalizedUser, AuthMode.ACCOUNT))
        serverUrl = normalizedUrl
        token = trimmedToken
        username = normalizedUser
        authMode = AuthMode.ACCOUNT
        persisted = saved
        return ConnectionApplyResult.Applied(normalizedUrl, trimmedToken, saved, normalizedUser, AuthMode.ACCOUNT)
    }

    /** Re-applies a previously saved credential pair (already verified by the caller). */
    fun applySaved(saved: SavedConnection): ConnectionApplyResult = when (saved.authMode) {
        AuthMode.ACCOUNT -> applyAccountSession(saved.serverUrl, saved.token, saved.username)
        AuthMode.DEV_TOKEN -> apply(saved.serverUrl, saved.token)
        AuthMode.NONE -> ConnectionApplyResult.Invalid("该连接没有可用的登录凭证")
    }

    fun updateVerifiedUsername(accountUsername: String) {
        val normalized = normalizeAuthUsername(accountUsername) ?: return
        if (authMode != AuthMode.ACCOUNT || token.isBlank() || serverUrl.isBlank()) return
        username = normalized
        if (persisted) {
            storage.save(StoredConnection(serverUrl, token, normalized, AuthMode.ACCOUNT))
        }
    }

    fun clearToken(suggestedServer: String? = null) {
        val next = suggestedServer?.let { normalizeServerBaseUrl(it, allowCleartext) }
        if (next != null && storage.save(StoredConnection(serverUrl = next))) {
            serverUrl = next
        } else {
            storage.clearToken()
        }
        token = ""
        username = ""
        authMode = AuthMode.NONE
        persisted = false
    }

    companion object {
        fun invalidServerUrlMessage(allowCleartext: Boolean): String =
            if (allowCleartext) "服务地址无效，请填写如 http://127.0.0.1:8080 或 https://host:port"
            else "正式版本仅支持 https:// 开头的安全服务地址"
    }
}

/**
 * Partitions local mini-app caches by canonical server origin in addition to the credential hash,
 * so switching between servers that happen to share a token never exposes one server's cached
 * bundle or offline snapshot under another server.
 */
internal fun serverScopedCacheDir(baseDir: File, namespace: String, serverUrl: String): File {
    val canonical = (normalizeServerBaseUrl(serverUrl, allowCleartext = true) ?: serverUrl.trim())
        .lowercase()
    if (canonical.isEmpty()) {
        return baseDir.resolve("$namespace-unconfigured")
    }
    if (canonical == DEFAULT_SERVER_BASE_URL) {
        return baseDir.resolve(namespace)
    }
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(canonical.encodeToByteArray())
        .joinToString("") { "%02x".format(it) }
    return baseDir.resolve("$namespace-servers").resolve(digest)
}
