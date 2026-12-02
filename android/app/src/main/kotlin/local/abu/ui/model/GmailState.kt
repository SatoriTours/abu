package local.abu.ui.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import local.abu.data.GmailClient
import local.abu.data.GmailDisconnect
import local.abu.data.GmailException
import local.abu.data.GmailMessage
import local.abu.data.GmailPage
import local.abu.data.GmailStart
import local.abu.data.GmailStatus
import local.abu.data.GmailSummary

internal interface GmailService {
    suspend fun status(token: String): GmailStatus
    suspend fun start(token: String, email: String): GmailStart
    suspend fun confirm(token: String, attemptId: String, email: String, browserCode: String): GmailStatus
    suspend fun cancel(token: String, attemptId: String)
    suspend fun inbox(token: String, pageToken: String? = null): GmailPage
    suspend fun message(token: String, id: String): GmailMessage
    suspend fun disconnect(token: String): GmailDisconnect
}

internal class ClientGmailService(private val client: GmailClient) : GmailService {
    override suspend fun status(token: String): GmailStatus = client.status(token)
    override suspend fun start(token: String, email: String): GmailStart = client.start(token, email)
    override suspend fun confirm(token: String, attemptId: String, email: String, browserCode: String): GmailStatus =
        client.confirm(token, attemptId, email, browserCode)
    override suspend fun cancel(token: String, attemptId: String) = client.cancel(token, attemptId)
    override suspend fun inbox(token: String, pageToken: String?): GmailPage = client.inbox(token, pageToken)
    override suspend fun message(token: String, id: String): GmailMessage = client.message(token, id)
    override suspend fun disconnect(token: String): GmailDisconnect = client.disconnect(token)
}

internal fun isValidGmailEmail(value: String): Boolean {
    if (value.length !in 3..254) return false
    if (value.count { it == '@' } != 1) return false
    if (value.startsWith('@') || value.endsWith('@')) return false
    return value.none { it <= ' ' || it >= '\u007f' }
}

internal fun isValidGmailBrowserCode(value: String): Boolean =
    value.length == 8 && value.all { it in '0'..'9' }

/**
 * In-memory state holder for the read-only Gmail family-account settings & board.
 *
 * Security invariants:
 * - Family account only (AuthMode.ACCOUNT); disabled and silent in dev-token mode.
 * - Never stores OAuth authorizationUrl, short-lived codes, browser confirmation codes,
 *   or email contents in savedState, disk cache, or logs.
 * - Strict epoch isolation rejects any late network response after logout/delete/account switch.
 * - Never auto-fills browserCode, never auto-replays confirm/start/disconnect on failure.
 */
internal class GmailState(
    private val service: GmailService,
    private val openSystemBrowser: (String) -> Boolean,
    private val onUnauthorized: (String) -> Unit = {},
) {
    private var serverUrl: String = ""
    private var username: String = ""
    private var token: String = ""
    private var authMode: AuthMode = AuthMode.NONE
    private var sessionEpoch: Long = 0L
    private var detailEpoch: Long = 0L

    var familyAccountEnabled by mutableStateOf(false)
        private set

    var status by mutableStateOf<GmailStatus?>(null)
        private set

    var emailInput by mutableStateOf("")
        private set

    var browserCodeInput by mutableStateOf("")
        private set

    var messages by mutableStateOf<List<GmailSummary>>(emptyList())
        private set

    var nextPageToken by mutableStateOf<String?>(null)
        private set

    private val visitedPageTokens = mutableSetOf<String>()

    var inboxLoaded by mutableStateOf(false)
        private set

    var selectedMessage by mutableStateOf<GmailMessage?>(null)
        private set

    var busy by mutableStateOf(false)
        private set

    var loadingInbox by mutableStateOf(false)
        private set

    var loadingMoreInbox by mutableStateOf(false)
        private set

    var loadingMessage by mutableStateOf(false)
        private set

    var error by mutableStateOf<String?>(null)
        private set

    var notice by mutableStateOf<String?>(null)
        private set

    val hasMoreMessages: Boolean
        get() = status?.state == "connected" && nextPageToken != null

    val canStartConnect: Boolean
        get() = familyAccountEnabled &&
            !busy &&
            (status?.state == "disconnected" || status?.state == "reconnect_required") &&
            isValidGmailEmail(emailInput.trim())

    val canSubmitConfirm: Boolean
        get() = familyAccountEnabled &&
            !busy &&
            status?.state == "awaiting_confirmation" &&
            !status?.attemptId.isNullOrBlank() &&
            !status?.email.isNullOrBlank() &&
            isValidGmailBrowserCode(browserCodeInput)

    fun bindSession(nextServerUrl: String, nextUsername: String, nextToken: String, nextAuthMode: AuthMode) {
        val normalizedUrl = nextServerUrl.trim().trimEnd('/')
        val normalizedUser = nextUsername.trim()
        val enabled = nextAuthMode == AuthMode.ACCOUNT && normalizedUrl.isNotBlank() && nextToken.isNotBlank()
        if (
            normalizedUrl == serverUrl &&
            normalizedUser == username &&
            nextToken == token &&
            nextAuthMode == authMode &&
            enabled == familyAccountEnabled
        ) {
            return
        }
        sessionEpoch++
        serverUrl = if (enabled) normalizedUrl else ""
        username = if (enabled) normalizedUser else ""
        token = if (enabled) nextToken else ""
        authMode = if (enabled) nextAuthMode else AuthMode.NONE
        familyAccountEnabled = enabled
        wipeInMemoryData()
    }

    fun resetSession() {
        sessionEpoch++
        serverUrl = ""
        username = ""
        token = ""
        authMode = AuthMode.NONE
        familyAccountEnabled = false
        wipeInMemoryData()
    }

    /** Clears transient sensitive inputs and invalidates any in-flight detail read when leaving, closing, or pausing. */
    fun onBoardClosed() {
        browserCodeInput = ""
        invalidateDetailVisibility()
    }

    fun onAppPaused() {
        browserCodeInput = ""
        invalidateDetailVisibility()
    }

    fun updateEmailInput(value: String) {
        emailInput = value
        error = null
    }

    /** Preserves raw characters including leading zeros; never auto-filled from URL or status. */
    fun updateBrowserCode(value: String) {
        browserCodeInput = value
        error = null
    }

    fun closeMessage() {
        invalidateDetailVisibility()
    }

    suspend fun refreshStatus(): Boolean {
        if (!familyAccountEnabled || busy) return false
        val opEpoch = sessionEpoch
        val opToken = token
        busy = true
        error = null
        return try {
            val fresh = service.status(opToken)
            if (isStale(opEpoch)) return false
            applyStatus(fresh)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isStale(opEpoch)) return false
            handleError(e, opToken, clearCodeOnAttemptInvalid = true)
            false
        } finally {
            if (!isStale(opEpoch)) busy = false
        }
    }

    suspend fun startConnect(): Boolean {
        if (!familyAccountEnabled || busy) return false
        val trimmedEmail = emailInput.trim()
        if (!isValidGmailEmail(trimmedEmail)) {
            error = "请输入有效的邮箱地址（仅限标准 ASCII 邮箱格式）。"
            return false
        }
        val opEpoch = sessionEpoch
        val opToken = token
        busy = true
        error = null
        notice = null
        browserCodeInput = ""
        return try {
            val started = service.start(opToken, trimmedEmail)
            if (isStale(opEpoch)) return false
            // authorizationUrl is already validated by GmailClient against Google's fixed HTTPS
            // authorize URL, gmail.readonly scope, and exact Abu HTTPS callback.
            // Pass straight to system browser without persisting, displaying, copying, or logging it.
            val launched = runCatching { openSystemBrowser(started.authorizationUrl) }.getOrDefault(false)
            if (isStale(opEpoch)) return false
            applyStatus(GmailStatus(state = "authorizing", email = trimmedEmail, attemptId = started.attemptId))
            if (!launched) {
                error = "已发起授权尝试，但无法打开系统浏览器。请检查系统浏览器后重试，或取消本次连接。"
                return false
            }
            notice = "已跳转系统浏览器完成 Google 只读授权；完成后请返回本页点击「刷新状态」。请勿向他人转发授权链接或确认码。"
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isStale(opEpoch)) return false
            handleError(e, opToken, clearCodeOnAttemptInvalid = true)
            false
        } finally {
            if (!isStale(opEpoch)) busy = false
        }
    }

    suspend fun confirmConnect(): Boolean {
        if (!familyAccountEnabled || busy) return false
        val currentStatus = status
        val attemptId = currentStatus?.attemptId
        val expectedEmail = currentStatus?.email
        if (currentStatus?.state != "awaiting_confirmation" || attemptId.isNullOrBlank() || expectedEmail.isNullOrBlank()) {
            error = "当前不在待确认状态，请先刷新状态。"
            return false
        }
        val code = browserCodeInput
        if (!isValidGmailBrowserCode(code)) {
            error = "确认码须为 8 位纯数字（保留前导零），请核对浏览器回调页后手动重新输入。"
            return false
        }
        val opEpoch = sessionEpoch
        val opToken = token
        busy = true
        error = null
        notice = null
        return try {
            val confirmed = service.confirm(opToken, attemptId, expectedEmail, code)
            if (isStale(opEpoch)) return false
            browserCodeInput = ""
            emailInput = ""
            applyStatus(confirmed)
            notice = "已确认连接 ${confirmed.email ?: expectedEmail}（仅只读权限）。"
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isStale(opEpoch)) return false
            val api = e as? GmailException
            val shouldRefreshStatus = api?.code in setOf("attempt_invalid", "mailbox_mismatch", "gmail_busy")
            handleError(e, opToken, clearCodeOnAttemptInvalid = true)
            if (shouldRefreshStatus && !isStale(opEpoch)) {
                val savedError = error
                runCatching { service.status(opToken) }
                    .onSuccess { refreshed ->
                        if (!isStale(opEpoch)) {
                            applyStatus(refreshed)
                            error = savedError
                        }
                    }
            }
            false
        } finally {
            if (!isStale(opEpoch)) busy = false
        }
    }

    suspend fun cancelConnect(): Boolean {
        if (!familyAccountEnabled || busy) return false
        val attemptId = status?.attemptId
        if (attemptId.isNullOrBlank()) return false
        val opEpoch = sessionEpoch
        val opToken = token
        busy = true
        error = null
        notice = null
        browserCodeInput = ""
        return try {
            service.cancel(opToken, attemptId)
            if (isStale(opEpoch)) return false
            applyStatus(GmailStatus(state = "disconnected", email = null, attemptId = null))
            notice = "已取消本次 Gmail 连接尝试。"
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isStale(opEpoch)) return false
            handleError(e, opToken, clearCodeOnAttemptInvalid = true)
            false
        } finally {
            if (!isStale(opEpoch)) busy = false
        }
    }

    suspend fun loadInbox(): Boolean {
        if (!familyAccountEnabled || loadingInbox || loadingMoreInbox || status?.state != "connected") return false
        val opEpoch = sessionEpoch
        val opToken = token
        loadingInbox = true
        error = null
        return try {
            val page = service.inbox(opToken, pageToken = null)
            if (isStale(opEpoch) || status?.state != "connected") return false
            messages = page.messages.distinctBy { it.id }
            visitedPageTokens.clear()
            nextPageToken = page.nextPageToken
            inboxLoaded = true
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isStale(opEpoch)) return false
            handleError(e, opToken, clearCodeOnAttemptInvalid = false)
            false
        } finally {
            if (!isStale(opEpoch)) loadingInbox = false
        }
    }

    suspend fun loadMoreInbox(): Boolean {
        if (!familyAccountEnabled || loadingInbox || loadingMoreInbox || status?.state != "connected") return false
        val cursor = nextPageToken ?: return false
        if (cursor in visitedPageTokens) {
            nextPageToken = null
            return false
        }
        val opEpoch = sessionEpoch
        val opToken = token
        loadingMoreInbox = true
        error = null
        return try {
            val page = service.inbox(opToken, pageToken = cursor)
            if (isStale(opEpoch) || status?.state != "connected") return false
            visitedPageTokens.add(cursor)
            val existingIds = messages.mapTo(HashSet()) { it.id }
            val fresh = page.messages.filter { it.id !in existingIds }.distinctBy { it.id }
            if (fresh.isNotEmpty()) {
                messages = messages + fresh
            }
            val next = page.nextPageToken
            nextPageToken = if (fresh.isEmpty() || next == null || next == cursor || next in visitedPageTokens) {
                null
            } else {
                next
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isStale(opEpoch)) return false
            handleError(e, opToken, clearCodeOnAttemptInvalid = false)
            false
        } finally {
            if (!isStale(opEpoch)) loadingMoreInbox = false
        }
    }

    suspend fun openMessage(id: String): Boolean {
        if (!familyAccountEnabled || loadingMessage || status?.state != "connected") return false
        val opSessionEpoch = sessionEpoch
        val opDetailEpoch = ++detailEpoch
        val opToken = token
        loadingMessage = true
        error = null
        return try {
            val detail = service.message(opToken, id)
            if (isStaleDetail(opSessionEpoch, opDetailEpoch) || status?.state != "connected") return false
            selectedMessage = detail
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isStaleDetail(opSessionEpoch, opDetailEpoch)) return false
            handleError(e, opToken, clearCodeOnAttemptInvalid = false)
            false
        } finally {
            if (!isStaleDetail(opSessionEpoch, opDetailEpoch)) loadingMessage = false
        }
    }

    suspend fun disconnect(): Boolean {
        if (!familyAccountEnabled || busy) return false
        val opEpoch = sessionEpoch
        val opToken = token
        busy = true
        error = null
        notice = null
        return try {
            val result = service.disconnect(opToken)
            if (isStale(opEpoch)) return false
            clearMailboxData()
            browserCodeInput = ""
            emailInput = ""
            status = GmailStatus(state = "disconnected", email = null, attemptId = null)
            notice = when (result.remoteRevocation) {
                "confirmed" -> "已断开连接，且服务端已确认撤销 Google 远端授权。"
                "unknown" -> "已断开本服务连接并清除本机展示，但无法确认 Google 远端是否已撤销授权；如需彻底撤权，请前往 Google 账号安全设置手动移除。"
                else -> "已断开连接（无须额外撤销远端授权）。"
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isStale(opEpoch)) return false
            handleError(e, opToken, clearCodeOnAttemptInvalid = false)
            false
        } finally {
            if (!isStale(opEpoch)) busy = false
        }
    }

    private fun isStale(opEpoch: Long): Boolean = opEpoch != sessionEpoch || !familyAccountEnabled

    private fun isStaleDetail(opSessionEpoch: Long, opDetailEpoch: Long): Boolean =
        isStale(opSessionEpoch) || opDetailEpoch != detailEpoch

    private fun invalidateDetailVisibility() {
        detailEpoch++
        selectedMessage = null
        loadingMessage = false
    }

    private fun applyStatus(next: GmailStatus) {
        val previousAttempt = status?.attemptId
        status = next
        if (next.state != "awaiting_confirmation" || next.attemptId != previousAttempt) {
            browserCodeInput = ""
        }
        if (next.state != "connected") {
            clearMailboxData()
        }
        if (next.state == "reconnect_required" && emailInput.isBlank() && !next.email.isNullOrBlank()) {
            emailInput = next.email.orEmpty()
        }
    }

    private fun clearMailboxData() {
        messages = emptyList()
        nextPageToken = null
        visitedPageTokens.clear()
        inboxLoaded = false
        invalidateDetailVisibility()
    }

    private fun wipeInMemoryData() {
        status = null
        emailInput = ""
        browserCodeInput = ""
        clearMailboxData()
        busy = false
        loadingInbox = false
        loadingMoreInbox = false
        loadingMessage = false
        error = null
        notice = null
    }

    private fun handleError(e: Exception, opToken: String, clearCodeOnAttemptInvalid: Boolean) {
        val api = e as? GmailException
        if (api?.code == "unauthorized" || api?.statusCode == 401) {
            wipeInMemoryData()
            error = "登录会话已失效，请重新登录。"
            onUnauthorized(opToken)
            return
        }
        when (api?.code) {
            "https_required" -> {
                error = "Gmail 连接与邮件读取仅支持 HTTPS 服务地址。请管理员为现有 Abu 地址配置 HTTPS 后再重试邮箱连接（不影响普通聊天与其他功能）。"
            }
            "gmail_unconfigured" -> {
                applyStatus(GmailStatus(state = "unconfigured", email = null, attemptId = null))
                error = null
            }
            "invalid_email" -> {
                error = "请输入有效的邮箱地址（仅限标准 ASCII 邮箱格式）。"
            }
            "invalid_browser_code" -> {
                error = "确认码不正确，请核对浏览器回调页上的 8 位数字后手动重新输入。"
            }
            "attempt_invalid" -> {
                if (clearCodeOnAttemptInvalid) browserCodeInput = ""
                error = "本次连接尝试已失效或确认码错误次数已达上限，请重新发起连接。"
            }
            "mailbox_mismatch" -> {
                if (clearCodeOnAttemptInvalid) browserCodeInput = ""
                error = "Google 授权返回的邮箱与预期邮箱不一致，本次连接已拒绝，请核对后重新连接。"
            }
            "gmail_busy" -> {
                error = "服务端正在处理另一项 Gmail 操作，尚未确认结果；请稍后刷新状态核实，切勿重复提交。"
            }
            "reconnect_required" -> {
                clearMailboxData()
                status = GmailStatus(state = "reconnect_required", email = status?.email, attemptId = null)
                error = "Gmail 授权已失效或被撤销，请重新连接以恢复只读查看。"
            }
            "gmail_not_connected" -> {
                clearMailboxData()
                status = GmailStatus(state = "disconnected", email = null, attemptId = null)
                error = "当前尚未连接 Gmail。"
            }
            "gmail_rate_limited" -> {
                error = "请求过于频繁，请稍后再试。"
            }
            "message_not_found" -> {
                selectedMessage = null
                error = "未找到该邮件，可能已被移除。"
            }
            "message_too_large", "response_too_large" -> {
                error = "该邮件内容超出安全读取大小限制，无法展示。"
            }
            "gmail_unavailable", "storage_unavailable" -> {
                error = "Gmail 服务或存储暂时不可用，请稍后再试。"
            }
            "gmail_request_ended", "connection_failed" -> {
                error = "网络回执不明或连接中断，无法确认服务端结果。请先点击「刷新状态」核实，切勿盲目重复提交。"
            }
            "invalid_response" -> {
                error = "服务端返回了未通过安全校验的响应，已拒绝处理。"
            }
            else -> {
                error = "操作未能完成，请稍后刷新状态重试。"
            }
        }
    }
}
