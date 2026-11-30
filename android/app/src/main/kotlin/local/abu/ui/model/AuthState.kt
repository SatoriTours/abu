package local.abu.ui.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import local.abu.data.AuthClient
import local.abu.data.AuthException
import local.abu.data.AuthIdentity
import local.abu.data.AuthSessionResult
import local.abu.data.HealthResult
import local.abu.data.isValidAuthPassword
import local.abu.data.normalizeAuthUsername
import local.abu.data.normalizeInviteCode
import local.abu.data.normalizeServerBaseUrl

internal enum class AuthTab(val label: String) {
    LOGIN("登录"),
    REGISTER("注册"),
}

internal enum class SessionPhase {
    UNAUTHENTICATED,
    RESTORING,
    OFFLINE_RECOVERY,
    AUTHENTICATED,
}

internal sealed interface HealthCheckState {
    data object Idle : HealthCheckState
    data object Checking : HealthCheckState
    data class Connected(val serverUrl: String) : HealthCheckState
    data class Failed(val message: String) : HealthCheckState
}

internal interface AuthService {
    suspend fun register(username: String, password: String, inviteCode: String, baseUrl: String): AuthSessionResult
    suspend fun login(username: String, password: String, baseUrl: String): AuthSessionResult
    suspend fun me(token: String, baseUrl: String): AuthIdentity
    suspend fun logout(token: String, baseUrl: String)
}

internal class ClientAuthService(private val client: AuthClient) : AuthService {
    override suspend fun register(
        username: String,
        password: String,
        inviteCode: String,
        baseUrl: String,
    ): AuthSessionResult = client.register(username, password, inviteCode, overrideBaseUrl = baseUrl)

    override suspend fun login(
        username: String,
        password: String,
        baseUrl: String,
    ): AuthSessionResult = client.login(username, password, overrideBaseUrl = baseUrl)

    override suspend fun me(token: String, baseUrl: String): AuthIdentity =
        client.me(token, overrideBaseUrl = baseUrl)

    override suspend fun logout(token: String, baseUrl: String) {
        client.logout(token, overrideBaseUrl = baseUrl)
    }
}

/**
 * Coordinates family-account authentication, startup session restoration (`/api/auth/me`),
 * offline recovery, logout/account switching, and 401 expiry without persisting passwords or
 * invite codes. Every transition increments `generation` so late async results cannot backfill.
 */
internal class AuthController(
    private val connection: ConnectionPreference,
    private val service: AuthService,
    private val checkHealth: suspend (String) -> HealthResult,
    private val onActivateSession: (serverUrl: String, token: String, clearSavedDrafts: Boolean) -> Unit = { _, _, _ -> },
    private val onClearSession: (previousServerUrl: String, previousToken: String) -> Unit = { _, _ -> },
) {
    val allowCleartext: Boolean get() = connection.allowCleartext

    var phase by mutableStateOf(initialPhase())
        private set
    var serverUrl by mutableStateOf(connection.serverUrl)
        private set
    var token by mutableStateOf(if (phase == SessionPhase.AUTHENTICATED) connection.token else "")
        private set
    var username by mutableStateOf(connection.username)
        private set
    var authMode by mutableStateOf(connection.authMode)
        private set
    var tokenPersisted by mutableStateOf(connection.persisted)
        private set

    // Form state (kept strictly in memory; passwords/invite codes are never persisted).
    var authTab by mutableStateOf(AuthTab.LOGIN)
        private set
    var serverUrlInput by mutableStateOf(connection.serverUrl)
        private set
    var usernameInput by mutableStateOf(connection.username)
        private set
    var passwordInput by mutableStateOf("")
        private set
    var inviteCodeInput by mutableStateOf("")
        private set
    var devTokenInput by mutableStateOf("")
        private set
    var devTokenExpanded by mutableStateOf(false)
        private set

    var busy by mutableStateOf(false)
        private set
    var authError by mutableStateOf<String?>(null)
        private set
    var sessionNotice by mutableStateOf<String?>(null)
        private set
    var restoreError by mutableStateOf<String?>(null)
        private set
    var healthState by mutableStateOf<HealthCheckState>(HealthCheckState.Idle)
        private set

    private var generation = 0L

    private fun initialPhase(): SessionPhase = when {
        connection.token.isBlank() || connection.serverUrl.isBlank() -> SessionPhase.UNAUTHENTICATED
        connection.authMode == AuthMode.ACCOUNT -> SessionPhase.RESTORING
        else -> SessionPhase.AUTHENTICATED
    }

    fun selectTab(tab: AuthTab) {
        if (busy) return
        authTab = tab
        authError = null
    }

    fun updateServerUrlInput(value: String) {
        serverUrlInput = value
        authError = null
        if (healthState !is HealthCheckState.Idle) healthState = HealthCheckState.Idle
    }

    fun updateUsernameInput(value: String) {
        usernameInput = value
        authError = null
    }

    fun updatePasswordInput(value: String) {
        passwordInput = value
        authError = null
    }

    fun updateInviteCodeInput(value: String) {
        inviteCodeInput = value
        authError = null
    }

    fun updateDevTokenInput(value: String) {
        devTokenInput = value
        authError = null
    }

    fun toggleDevTokenSection() {
        if (busy) return
        devTokenExpanded = !devTokenExpanded
        authError = null
    }

    /**
     * Verifies a restored account session against `GET /api/auth/me`.
     * - 200: enters authenticated state.
     * - 401: clears expired token and shows expiry notice on login screen.
     * - Unreachable / 5xx: keeps saved token and transitions to recoverable offline state.
     */
    suspend fun restoreSession() {
        if (phase != SessionPhase.RESTORING && phase != SessionPhase.OFFLINE_RECOVERY) return
        val savedToken = connection.token
        val savedUrl = connection.serverUrl
        if (savedToken.isBlank() || savedUrl.isBlank() || connection.authMode != AuthMode.ACCOUNT) {
            phase = SessionPhase.UNAUTHENTICATED
            return
        }
        if (busy) return
        val ticket = ++generation
        busy = true
        restoreError = null
        phase = SessionPhase.RESTORING
        try {
            val identity = service.me(savedToken, savedUrl)
            currentCoroutineContext().ensureActive()
            if (ticket != generation) return
            connection.updateVerifiedUsername(identity.username)
            serverUrl = savedUrl
            serverUrlInput = savedUrl
            token = savedToken
            username = identity.username
            usernameInput = identity.username
            authMode = AuthMode.ACCOUNT
            tokenPersisted = connection.persisted
            restoreError = null
            sessionNotice = null
            phase = SessionPhase.AUTHENTICATED
            onActivateSession(savedUrl, savedToken, false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: AuthException) {
            currentCoroutineContext().ensureActive()
            if (ticket != generation) return
            if (failure.statusCode == 401 || failure.code == "unauthorized") {
                expireSessionInternal(
                    previousUrl = savedUrl,
                    previousToken = savedToken,
                    preservedUsername = connection.username,
                    notice = "登录已失效，请重新登录",
                )
            } else {
                restoreError = failure.message ?: "无法连接服务器，请检查网络后重试"
                phase = SessionPhase.OFFLINE_RECOVERY
            }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            if (ticket != generation) return
            restoreError = "无法连接服务器，请检查网络或服务地址后重试"
            phase = SessionPhase.OFFLINE_RECOVERY
        } finally {
            if (ticket == generation) busy = false
        }
    }

    suspend fun submitAuth() {
        when (authTab) {
            AuthTab.LOGIN -> submitLogin()
            AuthTab.REGISTER -> submitRegister()
        }
    }

    suspend fun submitLogin() {
        if (busy) return
        val normalizedUrl = normalizeServerBaseUrl(serverUrlInput, allowCleartext)
        if (normalizedUrl == null) {
            authError = ConnectionPreference.invalidServerUrlMessage(allowCleartext)
            return
        }
        val normalizedUser = normalizeAuthUsername(usernameInput)
        if (normalizedUser == null) {
            authError = "账号名需为 3–32 位字母、数字、下划线或短横线"
            return
        }
        val rawPassword = passwordInput
        if (!isValidAuthPassword(rawPassword)) {
            authError = "密码长度需为 8–128 字节"
            return
        }
        val ticket = ++generation
        busy = true
        authError = null
        sessionNotice = null
        try {
            val result = service.login(normalizedUser, rawPassword, normalizedUrl)
            currentCoroutineContext().ensureActive()
            if (ticket != generation) return
            completeAccountAuth(normalizedUrl, result)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: AuthException) {
            currentCoroutineContext().ensureActive()
            if (ticket == generation) {
                authError = failure.message ?: "登录失败，请稍后重试"
            }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            if (ticket == generation) {
                authError = "无法连接服务器，请检查服务地址和网络"
            }
        } finally {
            if (ticket == generation) busy = false
        }
    }

    suspend fun submitRegister() {
        if (busy) return
        val normalizedUrl = normalizeServerBaseUrl(serverUrlInput, allowCleartext)
        if (normalizedUrl == null) {
            authError = ConnectionPreference.invalidServerUrlMessage(allowCleartext)
            return
        }
        val normalizedUser = normalizeAuthUsername(usernameInput)
        if (normalizedUser == null) {
            authError = "账号名需为 3–32 位字母、数字、下划线或短横线"
            return
        }
        val rawPassword = passwordInput
        if (!isValidAuthPassword(rawPassword)) {
            authError = "密码长度需为 8–128 字节"
            return
        }
        val normalizedInvite = normalizeInviteCode(inviteCodeInput)
        if (normalizedInvite == null) {
            authError = "请输入家庭管理员提供的邀请码"
            return
        }
        val ticket = ++generation
        busy = true
        authError = null
        sessionNotice = null
        try {
            val result = service.register(normalizedUser, rawPassword, normalizedInvite, normalizedUrl)
            currentCoroutineContext().ensureActive()
            if (ticket != generation) return
            completeAccountAuth(normalizedUrl, result)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: AuthException) {
            currentCoroutineContext().ensureActive()
            if (ticket == generation) {
                authError = failure.message ?: "注册失败，请稍后重试"
            }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            if (ticket == generation) {
                authError = "无法连接服务器，请检查服务地址和网络"
            }
        } finally {
            if (ticket == generation) busy = false
        }
    }

    /** Legacy developer-token path kept strictly for compatibility. */
    fun applyDevToken(): Boolean {
        if (busy) return false
        val previousUrl = serverUrl
        val previousToken = token
        val previousMode = authMode
        when (val applied = connection.apply(serverUrlInput, devTokenInput)) {
            is ConnectionApplyResult.Invalid -> {
                authError = applied.message
                return false
            }
            is ConnectionApplyResult.Applied -> {
                generation++
                val identityChanged = previousToken.isNotBlank() &&
                    (previousToken != applied.token || previousUrl != applied.serverUrl || previousMode != AuthMode.DEV_TOKEN)
                if (identityChanged) {
                    onClearSession(previousUrl, previousToken)
                }
                serverUrl = applied.serverUrl
                serverUrlInput = applied.serverUrl
                token = applied.token
                username = ""
                authMode = AuthMode.DEV_TOKEN
                tokenPersisted = applied.persisted
                clearSecretsInMemory()
                authError = null
                sessionNotice = null
                restoreError = null
                healthState = HealthCheckState.Idle
                phase = SessionPhase.AUTHENTICATED
                onActivateSession(applied.serverUrl, applied.token, identityChanged)
                return true
            }
        }
    }

    /**
     * Logs out the current session (best-effort `POST /api/auth/logout` for account sessions) and
     * unconditionally clears local encrypted credentials, drafts, and user caches so switching
     * accounts or servers never exposes previous data.
     */
    suspend fun logout(notice: String? = "已退出登录") {
        val oldUrl = serverUrl.ifBlank { connection.serverUrl }
        val oldToken = token.ifBlank { connection.token }
        val oldMode = authMode
        val ticket = ++generation
        busy = true
        try {
            if (oldMode == AuthMode.ACCOUNT && oldToken.isNotBlank() && oldUrl.isNotBlank()) {
                runCatching {
                    withTimeoutOrNull(3_000) {
                        service.logout(oldToken, oldUrl)
                    }
                }
            }
        } finally {
            if (ticket == generation) {
                connection.clearToken()
                onClearSession(oldUrl, oldToken)
                token = ""
                username = ""
                authMode = AuthMode.NONE
                tokenPersisted = false
                usernameInput = ""
                clearSecretsInMemory()
                authError = null
                restoreError = null
                healthState = HealthCheckState.Idle
                sessionNotice = notice
                phase = SessionPhase.UNAUTHENTICATED
                busy = false
            }
        }
    }

    /** Leaves offline recovery to switch server address or log in as another member. */
    fun switchAccountFromRecovery() {
        val oldUrl = serverUrl.ifBlank { connection.serverUrl }
        val oldToken = connection.token
        generation++
        connection.clearToken()
        onClearSession(oldUrl, oldToken)
        token = ""
        username = ""
        authMode = AuthMode.NONE
        tokenPersisted = false
        usernameInput = ""
        clearSecretsInMemory()
        authError = null
        restoreError = null
        sessionNotice = null
        healthState = HealthCheckState.Idle
        phase = SessionPhase.UNAUTHENTICATED
        busy = false
    }

    /**
     * Handles an account-level HTTP 401 reported by any business endpoint (bots, chat, tasks,
     * built-in apps, or generated apps). Ignores stale 401s belonging to an already-replaced token.
     */
    fun handleApiUnauthorized(failedToken: String) {
        if (failedToken.isBlank() || failedToken != token || phase != SessionPhase.AUTHENTICATED) return
        val preservedUser = if (authMode == AuthMode.ACCOUNT) username else ""
        val notice = if (authMode == AuthMode.ACCOUNT) "登录已失效，请重新登录" else "访问凭证已失效，请重新登录"
        generation++
        busy = false
        expireSessionInternal(
            previousUrl = serverUrl,
            previousToken = failedToken,
            preservedUsername = preservedUser,
            notice = notice,
        )
    }

    suspend fun checkServerHealth(targetRawUrl: String = if (phase == SessionPhase.AUTHENTICATED) serverUrl else serverUrlInput) {
        val normalized = normalizeServerBaseUrl(targetRawUrl, allowCleartext)
        if (normalized == null) {
            healthState = HealthCheckState.Failed(ConnectionPreference.invalidServerUrlMessage(allowCleartext))
            return
        }
        healthState = HealthCheckState.Checking
        val result = try {
            checkHealth(normalized)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            HealthResult.Failed("无法连接服务器，请检查服务地址和网络")
        }
        healthState = when (result) {
            HealthResult.Connected -> HealthCheckState.Connected(normalized)
            is HealthResult.Failed -> HealthCheckState.Failed(result.message)
        }
    }

    private fun completeAccountAuth(normalizedUrl: String, session: AuthSessionResult) {
        val previousUrl = serverUrl
        val previousToken = token
        val previousUser = username
        val previousMode = authMode
        when (val applied = connection.applyAccountSession(normalizedUrl, session.token, session.username)) {
            is ConnectionApplyResult.Invalid -> {
                authError = applied.message
            }
            is ConnectionApplyResult.Applied -> {
                val switchingContext = previousToken.isNotBlank() && (
                    previousUrl != applied.serverUrl ||
                        previousToken != applied.token ||
                        previousUser != applied.username ||
                        previousMode != AuthMode.ACCOUNT
                    )
                if (switchingContext) {
                    onClearSession(previousUrl, previousToken)
                }
                serverUrl = applied.serverUrl
                serverUrlInput = applied.serverUrl
                token = applied.token
                username = applied.username
                usernameInput = applied.username
                authMode = AuthMode.ACCOUNT
                tokenPersisted = applied.persisted
                clearSecretsInMemory()
                authError = null
                sessionNotice = null
                restoreError = null
                healthState = HealthCheckState.Idle
                phase = SessionPhase.AUTHENTICATED
                onActivateSession(applied.serverUrl, applied.token, true)
            }
        }
    }

    private fun expireSessionInternal(
        previousUrl: String,
        previousToken: String,
        preservedUsername: String,
        notice: String,
    ) {
        connection.clearToken()
        onClearSession(previousUrl, previousToken)
        token = ""
        username = ""
        authMode = AuthMode.NONE
        tokenPersisted = false
        serverUrlInput = previousUrl.ifBlank { connection.serverUrl }
        usernameInput = preservedUsername
        clearSecretsInMemory()
        authTab = AuthTab.LOGIN
        authError = null
        restoreError = null
        healthState = HealthCheckState.Idle
        sessionNotice = notice
        phase = SessionPhase.UNAUTHENTICATED
    }

    private fun clearSecretsInMemory() {
        passwordInput = ""
        inviteCodeInput = ""
        devTokenInput = ""
    }
}
