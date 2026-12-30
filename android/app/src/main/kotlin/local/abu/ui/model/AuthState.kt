package local.abu.ui.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import local.abu.data.AccountDeletionResult
import local.abu.data.AuthClient
import local.abu.data.AuthException
import local.abu.data.AuthIdentity
import local.abu.data.AuthSessionInfo
import local.abu.data.AuthSessionResult
import local.abu.data.HealthResult
import local.abu.data.isValidAuthPassword
import local.abu.data.normalizeAuthUsername
import local.abu.data.normalizeInviteCode
import local.abu.data.normalizeServerBaseUrl
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val SessionTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

internal fun parseRfc3339OrNull(value: String?): Instant? {
    if (value.isNullOrBlank()) return null
    return runCatching { OffsetDateTime.parse(value.trim()).toInstant() }.getOrNull()
}

internal fun formatSessionTimestamp(
    rfc3339: String,
    zone: ZoneId = ZoneId.systemDefault(),
): String {
    val instant = parseRfc3339OrNull(rfc3339) ?: return rfc3339
    return SessionTimeFormatter.withZone(zone).format(instant)
}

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

/**
 * Strictly bounded local scope for viewing/editing already-cached MiniApps while in
 * [SessionPhase.OFFLINE_RECOVERY]. Never grants authenticated API access or downgrades [SessionPhase].
 */
internal data class OfflineRecoveryScope(
    val serverUrl: String,
    val username: String,
    val token: String,
    val authGeneration: Long,
) {
    override fun toString(): String =
        "OfflineRecoveryScope(serverUrl=$serverUrl, username=$username, authGeneration=$authGeneration)"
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
    suspend fun changePassword(token: String, currentPassword: String, newPassword: String, baseUrl: String) {
        throw AuthException("当前服务器未启用修改密码接口", "auth_unavailable", 404)
    }

    suspend fun listSessions(token: String, baseUrl: String): List<AuthSessionInfo> {
        throw AuthException("当前服务器未启用账号会话接口", "auth_unavailable", 404)
    }

    suspend fun revokeSession(token: String, sessionId: String, baseUrl: String) {
        throw AuthException("当前服务器未启用账号会话接口", "auth_unavailable", 404)
    }

    suspend fun deleteAccount(
        token: String,
        currentPassword: String,
        confirmUsername: String,
        baseUrl: String,
    ): AccountDeletionResult {
        throw AuthException("当前服务器未启用账号注销接口", "auth_unavailable", 404)
    }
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

    override suspend fun changePassword(
        token: String,
        currentPassword: String,
        newPassword: String,
        baseUrl: String,
    ) {
        client.changePassword(token, currentPassword, newPassword, overrideBaseUrl = baseUrl)
    }

    override suspend fun listSessions(token: String, baseUrl: String): List<AuthSessionInfo> =
        client.listSessions(token, overrideBaseUrl = baseUrl)

    override suspend fun revokeSession(token: String, sessionId: String, baseUrl: String) {
        client.revokeSession(token, sessionId, overrideBaseUrl = baseUrl)
    }

    override suspend fun deleteAccount(
        token: String,
        currentPassword: String,
        confirmUsername: String,
        baseUrl: String,
    ): AccountDeletionResult =
        client.deleteAccount(token, currentPassword, confirmUsername, overrideBaseUrl = baseUrl)
}

/**
 * Coordinates family-account authentication, startup session restoration (`/api/auth/me`),
 * offline recovery, logout/account switching, account security (password rotation, session
 * inspection/revocation, account deletion), and 401 expiry without persisting passwords or
 * invite codes. Every session transition increments `generation` so late async results cannot
 * backfill, display another user's sessions, or clear a newer identity.
 */
internal class AuthController(
    private val connection: ConnectionPreference,
    private val service: AuthService,
    private val checkHealth: suspend (String) -> HealthResult,
    private val onActivateSession: (serverUrl: String, token: String, clearSavedDrafts: Boolean) -> Unit = { _, _, _ -> },
    private val onClearSession: (previousServerUrl: String, previousToken: String) -> Unit = { _, _ -> },
    private val onClearGroupChat: (String, String, String) -> Unit = { _, _, _ -> },
    private val onPurgeAccountLocalData: (serverUrl: String, username: String, token: String) -> Unit = { _, _, _ -> },
    private val savedConnections: SavedConnections? = null,
) {
    val allowCleartext: Boolean get() = connection.allowCleartext

    private fun canReturnTo(saved: SavedConnection): Boolean =
        saved.isUsable && saved.authMode != AuthMode.NONE &&
            normalizeServerBaseUrl(saved.serverUrl, allowCleartext) != null

    // A saved login is a suggestion, never a replacement for an empty active credential.
    // Resolve it only on entry/logout so recomposition cannot overwrite an edited address.
    val returnConnections: List<SavedConnection>
        get() = savedConnections?.connections.orEmpty()
            .filter(::canReturnTo)
            .sortedByDescending { it.accountKey == savedConnections?.activeKey }

    var phase by mutableStateOf(initialPhase())
        private set
    var serverUrl by mutableStateOf(
        if (phase == SessionPhase.UNAUTHENTICATED) returnConnections.firstOrNull()?.serverUrl ?: connection.serverUrl
        else connection.serverUrl,
    )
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
    var serverUrlInput by mutableStateOf(serverUrl)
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
    private var offlineRecoveryAllowed by mutableStateOf(false)
    var healthState by mutableStateOf<HealthCheckState>(HealthCheckState.Idle)
        private set

    // Family-account security state (strictly in memory; passwords/confirmations never persisted).
    var currentPasswordInput by mutableStateOf("")
        private set
    var newPasswordInput by mutableStateOf("")
        private set
    var confirmNewPasswordInput by mutableStateOf("")
        private set
    var passwordChangeBusy by mutableStateOf(false)
        private set
    var passwordChangeError by mutableStateOf<String?>(null)
        private set
    var passwordChangeConfirmPending by mutableStateOf(false)
        private set

    var sessions by mutableStateOf<List<AuthSessionInfo>>(emptyList())
        private set
    var sessionsLoaded by mutableStateOf(false)
        private set
    var sessionsLoading by mutableStateOf(false)
        private set
    var sessionsError by mutableStateOf<String?>(null)
        private set
    var sessionsNotice by mutableStateOf<String?>(null)
        private set
    var revokingSessionId by mutableStateOf<String?>(null)
        private set

    var deleteConfirmUsernameInput by mutableStateOf("")
        private set
    var deletePasswordInput by mutableStateOf("")
        private set
    var deleteAccountBusy by mutableStateOf(false)
        private set
    var deleteAccountError by mutableStateOf<String?>(null)
        private set

    val canManageFamilyAccount: Boolean
        get() = phase == SessionPhase.AUTHENTICATED &&
            authMode == AuthMode.ACCOUNT &&
            token.isNotBlank() &&
            username.isNotBlank() &&
            serverUrl.isNotBlank()

    /**
     * Non-null ONLY in [SessionPhase.OFFLINE_RECOVERY] after a connectivity or 5xx outage
     * (never on 401/403/404/4xx or dev-token mode) when the same verified family account
     * session is persisted in encrypted storage.
     */
    val offlineRecoveryScope: OfflineRecoveryScope?
        get() {
            if (phase != SessionPhase.OFFLINE_RECOVERY || !offlineRecoveryAllowed || busy) return null
            if (authMode != AuthMode.ACCOUNT || !tokenPersisted) return null
            val savedUrl = connection.serverUrl
            val savedUser = connection.username
            val savedToken = connection.token
            if (savedUrl.isBlank() || savedUser.isBlank() || savedToken.isBlank()) return null
            if (savedUrl != serverUrl || savedUser != username) return null
            return OfflineRecoveryScope(savedUrl, savedUser, savedToken, generation)
        }

    val accountSecurityBusy: Boolean
        get() = busy || passwordChangeBusy || revokingSessionId != null || deleteAccountBusy

    val canConfirmDeleteAccount: Boolean
        get() {
            if (!canManageFamilyAccount || accountSecurityBusy) return false
            val expected = normalizeAuthUsername(username) ?: return false
            return username == expected &&
                deleteConfirmUsernameInput == expected &&
                deletePasswordInput.isNotEmpty()
        }

    private var generation = 0L
    private var sessionsRequestSeq = 0L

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
        offlineRecoveryAllowed = false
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
            resetAccountSecurityState()
            restoreError = null
            sessionNotice = null
            phase = SessionPhase.AUTHENTICATED
            rememberActiveSavedConnection()
            onActivateSession(savedUrl, savedToken, false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: AuthException) {
            currentCoroutineContext().ensureActive()
            if (ticket != generation) return
            if (failure.statusCode == 401 || failure.code == "unauthorized") {
                offlineRecoveryAllowed = false
                expireSessionInternal(
                    previousUrl = savedUrl,
                    previousToken = savedToken,
                    preservedUsername = connection.username,
                    notice = "登录已失效，请重新登录",
                )
            } else {
                // Explicit 4xx rejections (including 403/404) are NOT valid authorization for offline recovery.
                val status = failure.statusCode
                val transientOutage = status == null || status >= 500
                offlineRecoveryAllowed = transientOutage &&
                    connection.authMode == AuthMode.ACCOUNT &&
                    connection.persisted &&
                    savedUrl.isNotBlank() &&
                    savedToken.isNotBlank() &&
                    connection.username.isNotBlank()
                restoreError = failure.message ?: "无法连接服务器，请检查网络后重试"
                phase = SessionPhase.OFFLINE_RECOVERY
            }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            if (ticket != generation) return
            offlineRecoveryAllowed = connection.authMode == AuthMode.ACCOUNT &&
                connection.persisted &&
                savedUrl.isNotBlank() &&
                savedToken.isNotBlank() &&
                connection.username.isNotBlank()
            restoreError = "无法连接服务器，请检查网络或服务地址后重试"
            phase = SessionPhase.OFFLINE_RECOVERY
        } finally {
            if (ticket == generation) busy = false
        }
    }

    /**
     * Leaves the authenticated view for the login form to add another server/account. The current
     * account is already persisted in the saved-connection list, so it can be switched back
     * without re-entering a password. No saved token or cache is deleted.
     */
    fun beginAddConnection() {
        if (busy) return
        generation++
        token = ""
        username = ""
        authMode = AuthMode.NONE
        tokenPersisted = false
        usernameInput = ""
        passwordInput = ""
        inviteCodeInput = ""
        devTokenInput = ""
        authTab = AuthTab.LOGIN
        authError = null
        restoreError = null
        healthState = HealthCheckState.Idle
        sessionNotice = "登录新的服务器或账号；完成后可在“服务器连接”随时切换。"
        phase = SessionPhase.UNAUTHENTICATED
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
                resetAccountSecurityState()
                clearSecretsInMemory()
                authError = null
                sessionNotice = null
                restoreError = null
                healthState = HealthCheckState.Idle
                phase = SessionPhase.AUTHENTICATED
                rememberActiveSavedConnection()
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
                if (oldMode == AuthMode.ACCOUNT) onClearGroupChat(oldUrl, username, oldToken)
                savedConnections?.forget(accountKeyOf(oldUrl, username, oldMode))
                connection.clearToken(returnConnections.firstOrNull()?.serverUrl)
                serverUrl = connection.serverUrl
                serverUrlInput = serverUrl
                onClearSession(oldUrl, oldToken)
                token = ""
                username = ""
                authMode = AuthMode.NONE
                tokenPersisted = false
                usernameInput = ""
                resetAccountSecurityState()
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
        resetAccountSecurityState()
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
        handleSessionExpired(failedToken, customNotice = null)
    }

    private fun handleSessionExpired(failedToken: String, customNotice: String?) {
        if (failedToken.isBlank() || failedToken != token || phase != SessionPhase.AUTHENTICATED) return
        val preservedUser = if (authMode == AuthMode.ACCOUNT) username else ""
        val notice = customNotice
            ?: if (authMode == AuthMode.ACCOUNT) "登录已失效，请重新登录" else "访问凭证已失效，请重新登录"
        generation++
        busy = false
        expireSessionInternal(
            previousUrl = serverUrl,
            previousToken = failedToken,
            preservedUsername = preservedUser,
            notice = notice,
        )
    }

    fun updateCurrentPasswordInput(value: String) {
        currentPasswordInput = value
        passwordChangeError = null
    }

    fun updateNewPasswordInput(value: String) {
        newPasswordInput = value
        passwordChangeError = null
    }

    fun updateConfirmNewPasswordInput(value: String) {
        confirmNewPasswordInput = value
        passwordChangeError = null
    }

    fun dismissPasswordChangeConfirmation() {
        passwordChangeConfirmPending = false
    }

    fun clearPasswordChangeForm() {
        currentPasswordInput = ""
        newPasswordInput = ""
        confirmNewPasswordInput = ""
        passwordChangeError = null
        passwordChangeConfirmPending = false
    }

    fun updateDeleteConfirmUsernameInput(value: String) {
        deleteConfirmUsernameInput = value
        deleteAccountError = null
    }

    fun updateDeletePasswordInput(value: String) {
        deletePasswordInput = value
        deleteAccountError = null
    }

    fun clearDeleteAccountForm() {
        deleteConfirmUsernameInput = ""
        deletePasswordInput = ""
        deleteAccountError = null
    }

    fun clearAccountSecurityForms() {
        clearPasswordChangeForm()
        clearDeleteAccountForm()
    }

    fun requestPasswordChangeConfirmation(): Boolean {
        if (!canManageFamilyAccount || accountSecurityBusy) return false
        val validationError = validatePasswordChangeInputs()
        if (validationError != null) {
            passwordChangeError = validationError
            passwordChangeConfirmPending = false
            return false
        }
        passwordChangeError = null
        passwordChangeConfirmPending = true
        return true
    }

    /**
     * Rotates the current family account's password via `POST /api/auth/password`.
     * Never auto-replays on network uncertainty or 429/404, never trims passwords, and clears
     * local session without calling `POST /api/auth/logout` when the server confirms rotation.
     */
    suspend fun submitChangePassword(): Boolean {
        if (!canManageFamilyAccount || accountSecurityBusy) return false
        val validationError = validatePasswordChangeInputs()
        if (validationError != null) {
            passwordChangeError = validationError
            passwordChangeConfirmPending = false
            return false
        }
        val capturedGen = generation
        val capturedUrl = serverUrl
        val capturedToken = token
        val capturedUser = username
        val curPwd = currentPasswordInput
        val newPwd = newPasswordInput
        passwordChangeConfirmPending = false
        passwordChangeBusy = true
        passwordChangeError = null
        return try {
            service.changePassword(capturedToken, curPwd, newPwd, capturedUrl)
            currentCoroutineContext().ensureActive()
            if (!isSameActiveAccount(capturedGen, capturedUrl, capturedToken, capturedUser)) return false
            completeInvalidatedAccountSession(
                previousUrl = capturedUrl,
                previousToken = capturedToken,
                preservedUsername = capturedUser,
                notice = "密码已修改，本机及其他设备登录均已退出，请使用新密码重新登录",
            )
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: AuthException) {
            currentCoroutineContext().ensureActive()
            if (!isSameActiveAccount(capturedGen, capturedUrl, capturedToken, capturedUser)) return false
            when {
                failure.code == "invalid_credentials" -> {
                    passwordChangeError = "当前密码不正确，请重新输入（本次登录未受影响）"
                }
                failure.statusCode == 401 || failure.code == "unauthorized" -> {
                    handleSessionExpired(capturedToken, customNotice = "登录已失效，请重新登录")
                }
                failure.statusCode == 429 || failure.code == "rate_limited" -> {
                    passwordChangeError = "修改密码尝试过于频繁，请稍后再试（未自动重试）"
                }
                failure.statusCode == 404 || failure.code == "auth_unavailable" -> {
                    passwordChangeError = "当前服务器暂不支持修改密码"
                }
                failure.code == "connection_failed" -> {
                    passwordChangeError = "网络连接异常，无法确认密码是否已修改。请勿自动重试；如登录已失效请使用新密码重新登录。"
                }
                else -> {
                    passwordChangeError = failure.message ?: "修改密码失败，请确认后重试"
                }
            }
            false
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            if (!isSameActiveAccount(capturedGen, capturedUrl, capturedToken, capturedUser)) return false
            passwordChangeError = "网络连接异常，无法确认密码是否已修改。请勿自动重试；如登录已失效请使用新密码重新登录。"
            false
        } finally {
            if (capturedGen == generation) {
                passwordChangeBusy = false
            }
        }
    }

    /** Loads the current family account's active sessions (`GET /api/auth/sessions`). */
    suspend fun loadSessions() {
        if (!canManageFamilyAccount) return
        val capturedGen = generation
        val capturedUrl = serverUrl
        val capturedToken = token
        val capturedUser = username
        val seq = ++sessionsRequestSeq
        sessionsLoading = true
        sessionsError = null
        sessionsNotice = null
        try {
            val loaded = service.listSessions(capturedToken, capturedUrl)
            currentCoroutineContext().ensureActive()
            if (!isSameActiveAccount(capturedGen, capturedUrl, capturedToken, capturedUser) || seq != sessionsRequestSeq) {
                return
            }
            sessions = loaded.sortedWith(
                compareByDescending<AuthSessionInfo> { it.current }
                    .thenByDescending { parseRfc3339OrNull(it.createdAt) ?: Instant.EPOCH },
            )
            sessionsLoaded = true
            sessionsError = null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: AuthException) {
            currentCoroutineContext().ensureActive()
            if (!isSameActiveAccount(capturedGen, capturedUrl, capturedToken, capturedUser) || seq != sessionsRequestSeq) {
                return
            }
            when {
                failure.statusCode == 401 || failure.code == "unauthorized" -> {
                    handleSessionExpired(capturedToken, customNotice = "登录已失效，请重新登录")
                }
                failure.statusCode == 429 || failure.code == "rate_limited" -> {
                    sessionsError = "查询登录列表过于频繁，请稍后再试"
                }
                failure.statusCode == 404 || failure.code == "auth_unavailable" -> {
                    sessionsError = "当前服务器暂不支持查看有效登录列表"
                }
                failure.code == "connection_failed" -> {
                    sessionsError = "无法连接服务器，未能获取有效登录列表，请检查网络后手动刷新"
                }
                else -> {
                    sessionsError = failure.message ?: "获取有效登录列表失败，请稍后刷新"
                }
            }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            if (!isSameActiveAccount(capturedGen, capturedUrl, capturedToken, capturedUser) || seq != sessionsRequestSeq) {
                return
            }
            sessionsError = "无法连接服务器，未能获取有效登录列表，请检查网络后手动刷新"
        } finally {
            if (capturedGen == generation && seq == sessionsRequestSeq) {
                sessionsLoading = false
            }
        }
    }

    /**
     * Revokes one active session (`DELETE /api/auth/sessions/{id}`).
     * Revoking the current session clears local credentials without posting `/api/auth/logout`;
     * revoking another session keeps local login active and removes that entry from the list.
     */
    suspend fun revokeSession(session: AuthSessionInfo): Boolean {
        if (!canManageFamilyAccount || accountSecurityBusy) return false
        val capturedGen = generation
        val capturedUrl = serverUrl
        val capturedToken = token
        val capturedUser = username
        revokingSessionId = session.id
        sessionsError = null
        sessionsNotice = null
        return try {
            service.revokeSession(capturedToken, session.id, capturedUrl)
            currentCoroutineContext().ensureActive()
            if (!isSameActiveAccount(capturedGen, capturedUrl, capturedToken, capturedUser)) return false
            if (session.current) {
                completeInvalidatedAccountSession(
                    previousUrl = capturedUrl,
                    previousToken = capturedToken,
                    preservedUsername = capturedUser,
                    notice = "已撤销当前登录，请重新登录",
                )
            } else {
                sessions = sessions.filterNot { it.id == session.id }
                sessionsNotice = "已撤销该登录会话，本机登录保持有效"
            }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: AuthException) {
            currentCoroutineContext().ensureActive()
            if (!isSameActiveAccount(capturedGen, capturedUrl, capturedToken, capturedUser)) return false
            when {
                failure.statusCode == 401 || failure.code == "unauthorized" -> {
                    handleSessionExpired(capturedToken, customNotice = "登录已失效，请重新登录")
                }
                failure.statusCode == 404 && failure.code == "session_not_found" -> {
                    sessionsError = "该会话不存在或已失效，请刷新列表核对"
                }
                failure.statusCode == 404 || failure.code == "auth_unavailable" -> {
                    sessionsError = "当前服务器暂不支持撤销登录会话"
                }
                failure.statusCode == 429 || failure.code == "rate_limited" -> {
                    sessionsError = "操作过于频繁，请稍后再试（未自动重试）"
                }
                failure.code == "connection_failed" -> {
                    sessionsError = "网络连接异常，无法确认该会话是否已撤销，请稍后刷新列表确认"
                }
                else -> {
                    sessionsError = failure.message ?: "撤销会话失败，请稍后刷新确认"
                }
            }
            false
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            if (!isSameActiveAccount(capturedGen, capturedUrl, capturedToken, capturedUser)) return false
            sessionsError = "网络连接异常，无法确认该会话是否已撤销，请稍后刷新列表确认"
            false
        } finally {
            if (capturedGen == generation && revokingSessionId == session.id) {
                revokingSessionId = null
            }
        }
    }

    /**
     * Permanently deletes the current family account (`POST /api/auth/delete-account`).
     * Requires exact character-for-character manual entry of the verified canonical username
     * (never trimmed, normalized, or case-folded) and current password, never auto-retries,
     * distinguishes `DELETED` (204) vs `PENDING` (202), never claims deletion on error/401 unauthorized,
     * and never purges or logs out a newer identity if the response arrives late.
     */
    suspend fun submitDeleteAccount(): AccountDeletionResult? {
        if (!canManageFamilyAccount || accountSecurityBusy) return null
        val capturedGen = generation
        val capturedUrl = serverUrl
        val capturedToken = token
        val capturedUser = username
        val expectedCanonicalUser = normalizeAuthUsername(capturedUser)
        val rawConfirmUsername = deleteConfirmUsernameInput
        val rawPassword = deletePasswordInput
        if (expectedCanonicalUser == null ||
            capturedUser != expectedCanonicalUser ||
            rawConfirmUsername != expectedCanonicalUser
        ) {
            deleteAccountError = "请逐字精确输入当前账号名（$capturedUser），区分大小写且不含多余空格"
            return null
        }
        if (rawPassword.isEmpty()) {
            deleteAccountError = "请输入当前密码以确认注销"
            return null
        }
        if (!isValidAuthPassword(rawPassword)) {
            deleteAccountError = "当前密码不正确，未执行注销，本机登录保持不变"
            return null
        }
        deleteAccountBusy = true
        deleteAccountError = null
        return try {
            val result = service.deleteAccount(capturedToken, rawPassword, rawConfirmUsername, capturedUrl)
            currentCoroutineContext().ensureActive()
            if (!isSameActiveAccount(capturedGen, capturedUrl, capturedToken, capturedUser)) return null
            onPurgeAccountLocalData(capturedUrl, capturedUser, capturedToken)
            val notice = when (result) {
                AccountDeletionResult.DELETED ->
                    "账号 @$capturedUser 已删除，本机登录与可定位私有残留已清理。"
                AccountDeletionResult.PENDING ->
                    "账号 @$capturedUser 注销请求已受理，服务器仍在清理；本机登录与可定位私有残留已清理。"
            }
            completeInvalidatedAccountSession(
                previousUrl = capturedUrl,
                previousToken = capturedToken,
                preservedUsername = "",
                notice = notice,
            )
            result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: AuthException) {
            currentCoroutineContext().ensureActive()
            if (!isSameActiveAccount(capturedGen, capturedUrl, capturedToken, capturedUser)) return null
            when {
                failure.code == "invalid_credentials" -> {
                    deleteAccountError = "当前密码不正确，未执行注销，本机登录保持不变"
                }
                failure.statusCode == 401 || failure.code == "unauthorized" -> {
                    handleSessionExpired(
                        failedToken = capturedToken,
                        customNotice = "当前会话已失效，请重新登录；无法仅凭此结果确认账号是否已注销",
                    )
                }
                failure.code == "confirmation_mismatch" -> {
                    deleteAccountError = "确认账号名不匹配，请完整输入当前账号名后再试（未执行注销）"
                }
                failure.statusCode == 429 || failure.code == "rate_limited" -> {
                    deleteAccountError = "注销尝试过于频繁，请稍后再试（未执行注销，未自动重试）"
                }
                failure.statusCode == 503 || failure.code == "service_unavailable" -> {
                    deleteAccountError = "服务器当前忙或暂不可用（503），注销未能完成，请稍后手动重试"
                }
                failure.statusCode == 404 || failure.code == "auth_unavailable" -> {
                    deleteAccountError = "当前服务器暂不支持账号注销"
                }
                failure.code == "connection_failed" -> {
                    deleteAccountError = "网络回执不明，无法确认服务器是否已受理注销。请勿自动重试；请检查网络后确认登录状态。"
                }
                else -> {
                    val detail = failure.message?.takeIf { it.isNotBlank() } ?: "服务器响应异常"
                    deleteAccountError = "$detail（未能确认注销完成）"
                }
            }
            null
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            if (!isSameActiveAccount(capturedGen, capturedUrl, capturedToken, capturedUser)) return null
            deleteAccountError = "网络回执不明，无法确认服务器是否已受理注销。请勿自动重试；请检查网络后确认登录状态。"
            null
        } finally {
            if (capturedGen == generation) {
                deleteAccountBusy = false
            }
        }
    }

    private fun validatePasswordChangeInputs(): String? {
        if (currentPasswordInput.isEmpty()) return "请输入当前密码"
        if (!isValidAuthPassword(currentPasswordInput)) return "当前密码不正确（密码长度需为 8–128 字节）"
        if (!isValidAuthPassword(newPasswordInput)) return "新密码长度需为 8–128 字节"
        if (newPasswordInput != confirmNewPasswordInput) return "两次输入的新密码不一致"
        if (newPasswordInput == currentPasswordInput) return "新密码不能与当前密码相同"
        return null
    }

    private fun isSameActiveAccount(
        expectedGeneration: Long,
        expectedUrl: String,
        expectedToken: String,
        expectedUsername: String,
    ): Boolean = expectedGeneration == generation &&
        phase == SessionPhase.AUTHENTICATED &&
        authMode == AuthMode.ACCOUNT &&
        serverUrl == expectedUrl &&
        token == expectedToken &&
        username == expectedUsername

    private fun completeInvalidatedAccountSession(
        previousUrl: String,
        previousToken: String,
        preservedUsername: String,
        notice: String,
    ) {
        generation++
        busy = false
        expireSessionInternal(
            previousUrl = previousUrl,
            previousToken = previousToken,
            preservedUsername = preservedUsername,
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

    private fun activeSavedSnapshot(): SavedConnection? {
        if (token.isBlank() || serverUrl.isBlank()) return null
        if (authMode == AuthMode.NONE) return null
        return SavedConnection(serverUrl, token, username, authMode).takeIf { it.isUsable }
    }

    private fun rememberActiveSavedConnection() {
        val snapshot = activeSavedSnapshot() ?: return
        savedConnections?.remember(snapshot, activate = true)
    }

    /**
     * Switches to another saved server/account after re-verifying its own token with
     * GET /api/auth/me. A stale token is dropped for that entry only; the current session is
     * kept when verification fails transiently, and no request ever borrows another entry's token.
     */
    suspend fun switchToSavedAccount(saved: SavedConnection): Boolean {
        if (busy) return false
        fun stillSaved() = saved in savedConnections?.connections.orEmpty()
        if (!canReturnTo(saved) || !stillSaved()) {
            authError = "该连接不可用，请重新选择或登录"
            return false
        }
        if (saved.accountKey == accountKeyOf(serverUrl, username, authMode) &&
            phase == SessionPhase.AUTHENTICATED &&
            saved.token == token
        ) {
            savedConnections?.select(saved.accountKey)
            return true
        }
        // Developer credentials have no family /api/auth/me identity; applying them directly keeps
        // the existing dev-token contract and never misreads a 401 as a lost family account.
        if (saved.authMode == AuthMode.DEV_TOKEN) {
            return when (val applied = connection.applySaved(saved)) {
                is ConnectionApplyResult.Invalid -> {
                    authError = applied.message
                    false
                }
                is ConnectionApplyResult.Applied -> {
                    generation++
                    serverUrl = applied.serverUrl
                    serverUrlInput = applied.serverUrl
                    token = applied.token
                    username = ""
                    usernameInput = ""
                    authMode = AuthMode.DEV_TOKEN
                    tokenPersisted = applied.persisted
                    resetAccountSecurityState()
                    clearSecretsInMemory()
                    authError = null
                    sessionNotice = null
                    restoreError = null
                    healthState = HealthCheckState.Idle
                    phase = SessionPhase.AUTHENTICATED
                    savedConnections?.select(saved.accountKey)
                    onActivateSession(applied.serverUrl, applied.token, false)
                    true
                }
            }
        }
        val ticket = ++generation
        val previousPhase = if (phase == SessionPhase.RESTORING) SessionPhase.UNAUTHENTICATED else phase
        busy = true
        authError = null
        restoreError = null
        try {
            val identity = service.me(saved.token, saved.serverUrl)
            currentCoroutineContext().ensureActive()
            if (ticket != generation || !stillSaved()) return false
            if (saved.authMode == AuthMode.ACCOUNT &&
                normalizeAuthUsername(identity.username) != saved.username
            ) {
                authError = "服务器返回的账号与保存的连接不一致，已取消切换"
                phase = previousPhase
                return false
            }
            when (val applied = connection.applySaved(saved)) {
                is ConnectionApplyResult.Invalid -> {
                    authError = applied.message
                    phase = previousPhase
                    return false
                }
                is ConnectionApplyResult.Applied -> {
                    serverUrl = applied.serverUrl
                    serverUrlInput = applied.serverUrl
                    token = applied.token
                    username = applied.username
                    usernameInput = applied.username
                    authMode = applied.authMode
                    tokenPersisted = applied.persisted
                    resetAccountSecurityState()
                    clearSecretsInMemory()
                    authError = null
                    sessionNotice = null
                    restoreError = null
                    healthState = HealthCheckState.Idle
                    phase = SessionPhase.AUTHENTICATED
                    val snapshot = activeSavedSnapshot()
                    if (snapshot != null) {
                        savedConnections?.remember(snapshot, activate = true)
                    }
                    onActivateSession(applied.serverUrl, applied.token, false)
                    return true
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: AuthException) {
            currentCoroutineContext().ensureActive()
            if (ticket != generation || !stillSaved()) return false
            if (failure.statusCode == 401 || failure.code == "unauthorized") {
                savedConnections?.forget(saved.accountKey)
                // Cancelling "add another" may be verifying the login still persisted for restart.
                if (previousPhase == SessionPhase.UNAUTHENTICATED && activeSavedConnection(connection) == saved) {
                    connection.clearToken(returnConnections.firstOrNull()?.serverUrl)
                }
                sessionNotice = "该连接的登录已失效，请重新登录后再切换"
            } else {
                authError = failure.message ?: "暂时无法连接该服务器，已保留当前会话"
            }
            phase = previousPhase
            return false
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            if (ticket != generation || !stillSaved()) return false
            authError = "暂时无法连接该服务器，已保留当前会话"
            phase = previousPhase
            return false
        } finally {
            if (ticket == generation) busy = false
        }
    }

    /** Re-enters the saved connection after cancelling "add another connection". */
    suspend fun resumeSavedConnection(): Boolean {
        val saved = returnConnections.firstOrNull() ?: return false
        return switchToSavedAccount(saved)
    }

    /** Removes one saved connection without touching the currently authenticated one. */
    fun forgetSavedConnection(accountKey: String): Boolean {
        if (accountKey == accountKeyOf(serverUrl, username, authMode) && phase == SessionPhase.AUTHENTICATED) {
            return false
        }
        return savedConnections?.forget(accountKey) ?: false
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
                resetAccountSecurityState()
                clearSecretsInMemory()
                authError = null
                sessionNotice = null
                restoreError = null
                healthState = HealthCheckState.Idle
                phase = SessionPhase.AUTHENTICATED
                rememberActiveSavedConnection()
                onActivateSession(applied.serverUrl, applied.token, false)
            }
        }
    }

    private fun expireSessionInternal(
        previousUrl: String,
        previousToken: String,
        preservedUsername: String,
        notice: String,
    ) {
        savedConnections?.forget(accountKeyOf(previousUrl, preservedUsername, authMode))
        connection.clearToken()
        onClearSession(previousUrl, previousToken)
        token = ""
        username = ""
        authMode = AuthMode.NONE
        tokenPersisted = false
        serverUrlInput = previousUrl.ifBlank { connection.serverUrl }
        usernameInput = preservedUsername
        resetAccountSecurityState()
        clearSecretsInMemory()
        authTab = AuthTab.LOGIN
        authError = null
        restoreError = null
        healthState = HealthCheckState.Idle
        sessionNotice = notice
        phase = SessionPhase.UNAUTHENTICATED
    }

    private fun resetAccountSecurityState() {
        offlineRecoveryAllowed = false
        sessionsRequestSeq++
        sessions = emptyList()
        sessionsLoaded = false
        sessionsLoading = false
        sessionsError = null
        sessionsNotice = null
        revokingSessionId = null
        passwordChangeBusy = false
        deleteAccountBusy = false
        clearAccountSecurityForms()
    }

    private fun clearSecretsInMemory() {
        passwordInput = ""
        inviteCodeInput = ""
        devTokenInput = ""
        clearAccountSecurityForms()
    }
}
