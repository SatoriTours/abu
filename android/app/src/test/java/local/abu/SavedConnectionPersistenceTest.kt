package local.abu

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import java.net.URLEncoder
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.*
import kotlinx.coroutines.test.runTest
import local.abu.data.AuthException
import local.abu.data.AuthIdentity
import local.abu.data.AuthSessionResult
import local.abu.data.HealthResult
import local.abu.ui.model.*

class SavedConnectionPersistenceTest {
    // Real storage adapter and AES-GCM. Only the Android preferences and keystore are replaced.
    private val values = mutableMapOf<String, Any>()
    private val secret = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
    private var available = true
    private var keyCreations = 0
    private val home = SavedConnection("https://home.example.com:8443", "a".repeat(33), "alice")
    private val work = SavedConnection("https://work.example.com", "b".repeat(33), "bob")
    private val dev = SavedConnection("https://dev.example.com", "c".repeat(33), "", AuthMode.DEV_TOKEN)

    private inline fun <reified T> proxy(crossinline call: (Any, String, Array<out Any?>) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { obj, method, args ->
            call(obj, method.name, args.orEmpty())
        } as T

    private fun editor(): SharedPreferences.Editor {
        val changes = mutableMapOf<String, Any?>()
        return proxy { obj, name, args ->
            when (name) {
                "putBoolean", "putString", "putStringSet", "remove" -> {
                    changes[args[0] as String] = args.getOrNull(1)
                    obj
                }
                "commit", "apply" -> {
                    changes.forEach { (k, v) -> if (v == null) values.remove(k) else values[k] = v }
                    true
                }
                else -> error(name)
            }
        }
    }

    private val prefs = proxy<SharedPreferences> { _, name, args ->
        when (name) {
            "getString", "getBoolean", "getStringSet" -> values[args[0]] ?: args[1]
            "contains" -> values.containsKey(args[0])
            "edit" -> editor()
            else -> error(name)
        }
    }

    private fun storage(legacy: ConnectionStorage = InMemoryConnectionStorage()) =
        AndroidSavedConnectionsStorage(prefs, legacy) { create ->
            if (create) keyCreations++
            secret.takeIf { available }
        }

    // Independent old writer: all five columns were form-encoded, including padded Base64.
    private fun legacyLine(entry: SavedConnection, seed: Int): String {
        val iv = ByteArray(12) { (it + seed).toByte() }.also { it[0] = 0xfb.toByte(); it[1] = 0xff.toByte() }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secret, GCMParameterSpec(128, iv))
        val encoder = Base64.getEncoder()
        return listOf(
            entry.serverUrl, entry.username, entry.authMode.wire,
            encoder.encodeToString(cipher.doFinal(entry.token.encodeToByteArray())), encoder.encodeToString(iv),
        ).joinToString("|") { URLEncoder.encode(it, "UTF-8") }
    }

    private fun seed(raw: String, active: SavedConnection = home) {
        values["initialized"] = true
        values["connections"] = raw
        values["active_key"] = active.accountKey
    }

    @Test fun oldEncryptedRowsSurviveColdStartAndKeepModesAndActiveAddress() {
        val raw = legacyLine(home, 1) + "\n" + legacyLine(dev, 2)
        assertTrue(listOf("%2B", "%2F", "%3D").all { it in raw })
        seed(raw, dev)
        val saved = SavedConnections(storage())
        assertEquals(listOf(home, dev), saved.connections)
        assertEquals(dev, saved.active)
        assertEquals(raw, values["connections"])
        assertEquals(0, keyCreations)
    }

    @Test fun actualWriterCanReopenAndUpdateWithoutPlaintext() {
        val saved = SavedConnections(storage())
        assertTrue(saved.remember(home))
        assertTrue(saved.remember(work))
        val raw = values["connections"] as String
        assertTrue("%3D" in raw)
        assertFalse(home.token in raw || work.token in raw)
        val reopened = SavedConnections(storage())
        assertEquals(listOf(home, work), reopened.connections)
        assertTrue(reopened.updateUsername(work.accountKey, "bobby"))
        assertEquals(work.copy(username = "bobby"), SavedConnections(storage()).active)
    }

    @Test fun partialDecodeCannotRewriteOldBytesOrReinstateAnExplicitLogout() {
        val good = legacyLine(home, 1)
        val other = legacyLine(work, 2)
        for (bad in listOf(other.replace("|account|", "|invalid|"), other.replace("|account|", "|none|"),
            other.replace("%2B", "%252B"), other.replace("%2B", "+"), other.dropLast(3), "wrong|columns")) {
            values.clear()
            val raw = "$good\n$bad"
            seed(raw)
            val saved = SavedConnections(storage())
            assertEquals(listOf(home), saved.connections)
            assertFalse(saved.remember(dev, activate = false))
            assertFalse(saved.updateUsername(home.accountKey, "different"))
            assertEquals(raw, values["connections"])
            assertTrue(saved.forget(home.accountKey))
            assertEquals(raw, values["connections"])
            assertTrue(SavedConnections(storage()).connections.isEmpty())
        }
    }

    @Test fun temporaryKeyLossCannotSeedFromActiveOrOverwriteAndLogoutStaysForgotten() {
        val raw = legacyLine(home, 1) + "\n" + legacyLine(work, 2)
        seed(raw)
        available = false
        val locked = SavedConnections(storage(), initialActive = home)
        assertTrue(locked.connections.isEmpty())
        assertFalse(locked.remember(dev))
        assertEquals(raw, values["connections"])
        assertEquals(0, keyCreations)
        locked.forget(home.accountKey)
        available = true
        val reopened = SavedConnections(storage())
        assertEquals(listOf(work), reopened.connections)
        assertEquals(work, reopened.active)
        assertEquals(raw, values["connections"])
    }

    @Test fun existingRecordsWithoutMigrationMarkerAreNotReplacedByLegacy() {
        val raw = legacyLine(home, 1)
        values["connections"] = raw
        val legacy = InMemoryConnectionStorage(StoredConnection(work.serverUrl, work.token, work.username, work.authMode))
        assertEquals(listOf(home), SavedConnections(storage(legacy)).connections)
        assertEquals(raw, values["connections"])
    }

    @Test fun loggedOutKeyCannotBeSeededAgainByStaleInitialActive() {
        seed(legacyLine(home, 1))
        available = false
        val locked = SavedConnections(storage())
        assertNotNull(locked.storageWarning)
        assertTrue(locked.forget(home.accountKey))
        available = true
        val reopened = SavedConnections(storage(), initialActive = home)
        assertTrue(reopened.connections.isEmpty())
        assertNull(reopened.active)
        assertTrue(SavedConnections(storage()).connections.isEmpty())
    }

    @Test fun verifiedSessionAndLogoutDuringKeyLossDoNotRewriteOtherLogins() = runTest {
        val raw = legacyLine(home, 1) + "\n" + legacyLine(work, 2)
        seed(raw)
        available = false
        val current = InMemoryConnectionStorage(StoredConnection(home.serverUrl, home.token, home.username, home.authMode))
        val registry = SavedConnections(storage(current), home)
        val auth = AuthController(ConnectionPreference(current, false), object : AuthService {
            override suspend fun register(username: String, password: String, inviteCode: String, baseUrl: String) = error("register")
            override suspend fun login(username: String, password: String, baseUrl: String) = AuthSessionResult("new-session", username)
            override suspend fun me(token: String, baseUrl: String) = AuthIdentity("alice")
            override suspend fun logout(token: String, baseUrl: String) = Unit
        }, { HealthResult.Connected }, savedConnections = registry)
        auth.restoreSession()
        assertEquals(SessionPhase.AUTHENTICATED, auth.phase)
        assertNotNull(registry.storageWarning)
        auth.logout()
        assertEquals(raw, values["connections"])
        auth.updateServerUrlInput("https://new.example.com")
        auth.updateUsernameInput("charlie")
        auth.updatePasswordInput("example-password")
        auth.submitLogin()
        assertEquals(SessionPhase.AUTHENTICATED, auth.phase)
        assertTrue(registry.connections.isEmpty())
        assertEquals(raw, values["connections"])
        auth.logout()
        available = true
        assertEquals(listOf(work), SavedConnections(storage()).connections)
    }

    @Test fun missingSingleConnectionKeyDoesNotDestroyTheEncryptedLegacyRecord() {
        // AndroidKeyStore is deliberately absent on the host JVM.
        values["server_url"] = home.serverUrl
        values["username"] = home.username
        values["auth_mode"] = "account"
        values["token_enc"] = "opaque-test-value"
        values["token_iv"] = "opaque-test-iv"
        val original = values.toMap()
        val single = AndroidConnectionStorage(prefs)
        assertTrue(single.load().token.isEmpty())
        assertEquals(original, values)
        assertFalse(single.save(StoredConnection(work.serverUrl, work.token, work.username, work.authMode)))
        single.clearToken()
        for ((k, v) in original) assertEquals(v, values[k])
    }

    @Test fun staleRegistryAndDuplicateKeysNeverOverwriteTheOnlyCopy() {
        val raw = legacyLine(home, 1)
        seed(raw)
        val stale = SavedConnections(storage())
        values["connections"] = "$raw\n" + legacyLine(work, 2)
        assertFalse(stale.remember(dev))
        assertEquals(listOf(home, work), SavedConnections(storage()).connections)
        val duplicate = "$raw\n" + legacyLine(home.copy(token = "other"), 3)
        seed(duplicate)
        val ambiguous = SavedConnections(storage())
        assertTrue(ambiguous.connections.isEmpty())
        assertNotNull(ambiguous.storageWarning)
        assertFalse(ambiguous.remember(work))
        assertEquals(duplicate, values["connections"])
    }

    @Test fun onlyOneLayerOfEscapingAndAuthenticCompleteFieldsAreAccepted() {
        val special = home.copy(token = "a+b/c=%2B%25")
        val good = legacyLine(special, 1)
        val line = legacyLine(work, 2)
        val cipher = line.split("|")[3]
        val wrongTag = (if (cipher.first() == 'A') "B" else "A") + cipher.drop(1)
        for (bad in listOf(
            line.replace(cipher, wrongTag), line.replace("%3D", ""), line.replace("bob", "+bob"),
            line.replace("bob", "b%2Bob"), line.replace("bob", "b%zzob"),
            line.replace("%3A", "%253A"), line.replace("|account|", "|dev_token|"),
            legacyLine(dev.copy(token = "short"), 3), legacyLine(work.copy(token = "bad token"), 4),
        )) {
            val raw = "$good\n$bad"
            seed(raw)
            val registry = SavedConnections(storage())
            assertEquals(listOf(special), registry.connections)
            assertNotNull(registry.storageWarning)
            assertFalse(registry.remember(dev))
            assertEquals(raw, values["connections"])
        }
    }

    @Test fun keyLossAfterOpenDoesNotReplaceLastRowOnLogout() {
        val raw = legacyLine(home, 1)
        seed(raw)
        val registry = SavedConnections(storage())
        available = false
        assertTrue(registry.forget(home.accountKey))
        assertEquals(raw, values["connections"])
        available = true
        assertTrue(SavedConnections(storage()).connections.isEmpty())
    }

    @Test fun rejectedSavedAccountIsExcludedEvenWhenAnotherRowCannotDecrypt() = runTest {
        val raw = legacyLine(home, 1) + "\n" + legacyLine(work, 2) + "\nmalformed"
        seed(raw)
        val registry = SavedConnections(storage())
        val attempts = mutableListOf<Pair<String, String>>()
        val auth = AuthController(ConnectionPreference(InMemoryConnectionStorage(), false), object : AuthService {
            override suspend fun register(username: String, password: String, inviteCode: String, baseUrl: String) = error("register")
            override suspend fun login(username: String, password: String, baseUrl: String) = error("login")
            override suspend fun me(token: String, baseUrl: String): AuthIdentity {
                attempts += baseUrl to token
                throw AuthException("expired", "unauthorized", 401)
            }
            override suspend fun logout(token: String, baseUrl: String) = error("logout")
        }, { HealthResult.Connected }, savedConnections = registry)
        assertTrue(attempts.isEmpty())
        assertFalse(auth.switchToSavedAccount(work))
        assertFalse(auth.switchToSavedAccount(work))
        assertEquals(listOf(work.serverUrl to work.token), attempts)
        assertEquals(listOf(home), SavedConnections(storage()).connections)
        assertEquals(raw, values["connections"])
    }

    @Test fun logoutOfTemporaryLoginAndRestartRestoresOnlyTheRemainingSuggestion() {
        val registry = SavedConnections(storage())
        assertTrue(registry.remember(home))
        assertTrue(registry.remember(work))
        assertTrue(SavedConnections(storage()).forget(work.accountKey))
        val reopened = SavedConnections(storage())
        assertEquals(listOf(home), reopened.connections)
        assertEquals(home, reopened.active)
        assertNull(reopened.storageWarning)
    }
}
