package local.abu.ui.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import local.abu.data.BrowserCredential
import local.abu.data.BrowserException
import local.abu.data.BrowserIdentity
import local.abu.data.BrowserInput
import local.abu.data.BrowserService
import local.abu.data.BrowserSession
import local.abu.data.BrowserTaskRecord
import local.abu.data.DEFAULT_BOT_ID
import java.util.UUID

internal class BrowserState(
    private val service: BrowserService,
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {
    var enabled by mutableStateOf<Boolean?>(null)
        private set
    var reason by mutableStateOf("")
        private set
    var modelConfigured by mutableStateOf<Boolean?>(null)
        private set
    var identities by mutableStateOf(emptyList<BrowserIdentity>())
        private set
    var selectedIdentityId by mutableStateOf("default")
        private set
    var session by mutableStateOf<BrowserSession?>(null)
        private set
    var tasks by mutableStateOf(emptyList<BrowserTaskRecord>())
        private set
    var credentials by mutableStateOf(emptyList<BrowserCredential>())
        private set
    var frame by mutableStateOf<ByteArray?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var notice by mutableStateOf<String?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var selectedBotId by mutableStateOf(DEFAULT_BOT_ID)

    // Every mutating action advances the epoch; late frames or responses from an older
    // generation must never replace the current screen or session.
    private var epoch = 0
    private fun begin(): Int = ++epoch

    val isHolder: Boolean get() = session?.holder == "manual" && session?.token?.isNotBlank() == true
    val canOpen: Boolean get() = enabled == true && session?.open != true
    val queuedCount: Int get() = tasks.count { it.status == "queued" || it.status == "running" || it.status == "waiting_handover" }
    val visibleTasks: List<BrowserTaskRecord> get() = tasks

    fun selectIdentity(id: String) {
        if (id == selectedIdentityId) return
        begin()
        selectedIdentityId = id
        session = identities.firstOrNull { it.id == id }?.session
        tasks = emptyList()
        credentials = emptyList()
        frame = null
        error = null
    }

    fun selectBot(id: String) { selectedBotId = id }

    suspend fun refresh(token: String) {
        if (token.isBlank()) {
            enabled = null
            error = "请先登录服务器"
            return
        }
        val e = epoch
        try {
            val status = service.status(token)
            if (e != epoch) return
            enabled = status.enabled
            reason = status.reason
            modelConfigured = status.modelConfigured
            identities = status.identities
            if (identities.none { it.id == selectedIdentityId }) {
                identities.firstOrNull()?.let { selectedIdentityId = it.id }
            }
            val listed = identities.firstOrNull { it.id == selectedIdentityId }?.session
            if (listed != null) {
                if (session?.generation != listed.generation || session?.identityId != listed.identityId) frame = null
                adopt(listed)
            } else { session = null; frame = null }
            error = null
            if (status.enabled) loadIdentityData(token)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: BrowserException) {
            fail(failure)
        } catch (_: Exception) {
            error = "浏览器状态加载失败"
        }
    }

    suspend fun setGrant(token: String, botId: String, granted: Boolean, confirmShare: Boolean = false, expectedRevision: Long = 0) {
        try {
            service.setGrant(token, selectedIdentityId, botId, granted, confirmShare, expectedRevision)
            notice = if (granted) "已授权该角色使用此浏览器身份" else "已撤回授权"
            refresh(token)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: BrowserException) {
            fail(failure)
        }
    }

    suspend fun ensureBotIdentity(token: String, botId: String) {
        if (botId.isBlank()) return
        if (selectedBotId != botId) {
            begin()
            selectedBotId = botId
            session = null
            tasks = emptyList()
            credentials = emptyList()
            frame = null
        }
        val e = epoch
        try {
            val identity = service.ensureBotIdentity(token, botId)
            val status = service.status(token)
            if (e != epoch) return
            enabled = status.enabled
            reason = status.reason
            modelConfigured = status.modelConfigured
            identities = status.identities
            selectedIdentityId = identity.id
            val listed = identities.firstOrNull { it.id == identity.id }?.session
            if (listed != null) adopt(listed) else { session = null; frame = null }
            error = null
            if (status.enabled) loadIdentityData(token)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: BrowserException) {
            fail(failure)
        }
    }

    suspend fun shareIdentity(token: String, identityId: String, botId: String, revision: Long) {
        try {
            service.setGrant(token, identityId, botId, granted = true, confirmShare = true, expectedRevision = revision)
            refresh(token)
            if (botId == selectedBotId) selectIdentity(identityId)
            notice = "已明确共享该浏览器身份"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: BrowserException) {
            fail(failure)
        }
    }

    suspend fun openLookup(token: String, botId: String, ticket: local.abu.data.LookupHandoff) {
        if (busy) return
        val identity = identities.firstOrNull { it.id == selectedIdentityId }
        if (enabled != true || !ticket.opened || ticket.expires <= System.currentTimeMillis() / 1000 ||
            selectedBotId != botId || identity?.ownerBotId != botId || botId !in identity.grants ||
            identity.revision != ticket.revision
        ) {
            error = "接管已过期或当前身份不匹配，请返回原对话重新核对"
            return
        }
        when {
            session?.open != true -> open(token, ticket.url)
            isHolder && session?.identityId == identity.id && session?.activeTask.isNullOrBlank() ->
                input(token, BrowserInput("navigate", url = ticket.url))
            else -> error = "该身份正在使用中，请先关闭原浏览器或完成原任务"
        }
    }

    suspend fun open(token: String, url: String? = null) {
        if (busy) return
        val e = begin()
        busy = true
        try {
            val next = service.openSession(token, selectedIdentityId, url)
            if (e != epoch) return
            adopt(next)
            error = null
            notice = null
            refreshTasks(token)
            refreshFrame(token)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: BrowserException) {
            fail(failure)
        } finally {
            busy = false
        }
    }

    suspend fun claim(token: String, force: Boolean) {
        val current = session ?: return
        if (busy) return
        val e = begin()
        busy = true
        try {
            val next = service.claimSession(token, current.identityId, current.generation, current.token, force)
            if (e != epoch) return
            adopt(next)
            error = null
            notice = "已接管浏览器"
            refreshFrame(token)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: BrowserException) {
            fail(failure)
        } finally {
            busy = false
        }
    }

    suspend fun release(token: String) {
        val current = session ?: return
        if (!isHolder) return
        val e = begin()
        busy = true
        try {
            val next = service.releaseSession(token, current.identityId, current.generation, current.token)
            if (e != epoch) return
            adopt(next)
            notice = "已交还浏览器，页面保持打开"
            error = null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: BrowserException) {
            fail(failure)
        } finally {
            busy = false
        }
    }

    suspend fun close(token: String) {
        val current = session ?: return
        val e = begin()
        busy = true
        try {
            service.closeSession(token, current.identityId, current.generation, current.token)
            if (e != epoch) return
            session = null
            frame = null
            tasks = emptyList()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: BrowserException) {
            fail(failure)
        } finally {
            busy = false
        }
    }

    suspend fun input(token: String, input: BrowserInput) {
        val current = session ?: return
        if (!isHolder) return
        val e = begin()
        try {
            val next = service.input(token, current.identityId, current.generation, current.token, input)
            if (e != epoch) return
            adopt(next)
            error = null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: BrowserException) {
            if (failure.code == "stale_generation" && e == epoch && session?.generation == current.generation) {
                session = current.copy(token = "")
            }
            fail(failure)
        }
    }

    suspend fun refreshFrame(token: String) {
        val current = session ?: return
        if (!current.open || current.token.isBlank()) return
        val e = epoch
        try {
            val next = service.screen(token, current.identityId, current.generation, current.token)
            if (e == epoch && session?.identityId == current.identityId && session?.generation == current.generation && session?.token == current.token) {
                frame = next
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: BrowserException) {
            if (failure.code == "stale_generation" && e == epoch && session?.identityId == current.identityId && session?.generation == current.generation && session?.token == current.token) {
                // Only the exact request that lost control may clear it. A late frame from an
                // older token must not erase a newer claim response.
                session = current.copy(token = "")
                frame = null
                fail(failure)
            }
        } catch (_: Exception) {
            // A transient frame failure leaves the previous image in place.
        }
    }

    suspend fun refreshTasks(token: String) {
        val current = session
        val identityId = current?.identityId ?: selectedIdentityId
        if (identityId.isBlank()) return
        val e = epoch
        try {
            val next = service.listTasks(token, identityId)
            if (e == epoch && (session?.identityId ?: selectedIdentityId) == identityId) tasks = next
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: BrowserException) {
            if (current != null && failure.code == "stale_generation" && e == epoch && session?.identityId == current.identityId && session?.generation == current.generation && session?.token == current.token) {
                session = current.copy(token = "")
                frame = null
                fail(failure)
            }
        }
    }

    suspend fun refreshCredentials(token: String) {
        val identity = selectedIdentityId
        try {
            val next = service.listCredentials(token, identity)
            if (selectedIdentityId == identity) credentials = next
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: BrowserException) {
            fail(failure)
        }
    }

    suspend fun submitBotTask(token: String, content: String, sessionId: String = "") {
        val current = session ?: return
        if (content.isBlank()) return
        if (busy) return
        busy = true
        try {
            service.createTask(token, current.identityId, newId(), selectedBotId, content.trim(), sessionId)
            error = null
            notice = "已交给角色执行；同一身份的其它操作会排队"
            refreshTasks(token)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: BrowserException) {
            fail(failure)
        } finally {
            busy = false
        }
    }

    suspend fun submitGoogleTask(token: String, query: String, sessionId: String = "") {
        val current = session ?: return
        if (query.isBlank()) return
        if (busy) return
        busy = true
        try {
            service.createTask(token, current.identityId, newId(), selectedBotId, query.trim(), sessionId, "google_first_result")
            error = null
            notice = "已提交 Google 首条结果只读查询；真实搜索可能被 CAPTCHA/网络策略阻断"
            refreshTasks(token)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: BrowserException) {
            fail(failure)
        } finally {
            busy = false
        }
    }

    suspend fun submitPublicPageRead(token: String, url: String, sessionId: String = "") {
        val identityId = session?.identityId ?: selectedIdentityId
        val target = url.trim()
        if (target.isBlank() || identityId.isBlank()) return
        if (busy) return
        busy = true
        try {
            service.createTask(token, identityId, newId(), selectedBotId, target, sessionId, "public_page_read")
            error = null
            notice = "已提交公开网页读取；页面上的登录、同意或表单不会自动处理"
            refreshTasks(token)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: BrowserException) {
            fail(failure)
        } finally {
            busy = false
        }
    }

    suspend fun cancelTask(token: String, taskId: String) {
        try {
            service.cancelTask(token, taskId)
            refreshTasks(token)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: BrowserException) {
            fail(failure)
        }
    }

    suspend fun resumeTask(token: String, taskId: String) {
        val current = session ?: return
        val e = begin()
        try {
            val resumed = service.resumeTask(token, taskId, current.generation, current.token)
            if (e != epoch) return
            val google = resumed.kind == "google_first_result" && resumed.stage.isNotBlank()
            if (google) {
                notice = "验证完成，继续读取原任务"
                refresh(token)
                refreshFrame(token)
            } else {
                session = current.copy(holder = "none", token = "")
                frame = null
                notice = "已标记人工完成；原任务页面已注销"
                refreshTasks(token)
                refreshFrame(token)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: BrowserException) {
            fail(failure)
        }
    }

    suspend fun saveCredential(token: String, name: String, url: String, username: String, password: String) {
        try {
            service.saveCredential(token, selectedIdentityId, name, url, username, password, listOf(selectedBotId))
            notice = "密码已保存到本账号的加密凭据库"
            error = null
            refreshCredentials(token)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: BrowserException) {
            fail(failure)
        }
    }

    suspend fun submitCredentialLogin(token: String, name: String) {
        val current = session ?: return
        val e = begin()
        try {
            service.submitCredentialLogin(token, current.identityId, name, current.generation, current.token, confirm = true)
            if (e != epoch) return
            notice = "已通过独立确认发起登录提交"
            error = null
            refreshFrame(token)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: BrowserException) {
            fail(failure)
        }
    }

    suspend fun deleteCredential(token: String, name: String) {
        try {
            service.deleteCredential(token, selectedIdentityId, name)
            notice = "已删除保存的密码"
            refreshCredentials(token)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: BrowserException) {
            fail(failure)
        }
    }

    suspend fun clearLogin(token: String) {
        val current = session ?: return
        try {
            val e = begin()
            val next = service.clearLogin(token, current.identityId, current.generation, current.token)
            if (e != epoch) return
            adopt(next)
            notice = "已清除登录状态，保存的密码仍保留"
            frame = null
            error = null
            refreshFrame(token)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: BrowserException) {
            fail(failure)
        }
    }

    fun dismissNotice() { notice = null }
    fun dismissError() { error = null }

    private suspend fun loadIdentityData(token: String) {
        val current = session
        if (current == null || !current.open) {
            credentials = emptyList()
            frame = null
            refreshTasks(token)
            return
        }
        refreshTasks(token)
        refreshCredentials(token)
        refreshFrame(token)
    }

    private fun adopt(next: BrowserSession) {
        val preserved = when {
            next.token.isNotBlank() -> next.token
            session?.identityId == next.identityId && session?.generation == next.generation -> session?.token.orEmpty()
            else -> ""
        }
        session = next.copy(token = preserved)
    }

    private fun fail(failure: BrowserException) {
        error = when (failure.code) {
            "stale_generation" -> "页面已被接管或已交还，请重新接管后再操作"
            "browser_bot_not_authorized" -> "该角色尚未获得此浏览器身份的授权"
            "browser_origin_mismatch" -> "当前页面不是保存密码时的 HTTPS 站点，已拒绝填入"
            "browser_url_not_allowed" -> "该网址不在服务器允许的域名范围内"
            "browser_queue_full" -> "此身份的浏览器队列已满"
            "browser_credential_not_found" -> "没有找到这条保存的密码"
            "browser_disabled" -> "服务器未启用浏览器功能"
            "browser_handover_timeout" -> "页面仍在执行，稍后再接管"
            "browser_page_quarantined" -> "旧任务页面未能安全注销，此身份已停止；请关闭后重开"
            "browser_close_failed" -> "浏览器进程未确认退出，此身份已隔离；请重试关闭"
            "browser_quarantined" -> "此身份正在关闭或已隔离；请先完成关闭"
            "stale_identity" -> "身份授权已变化，请刷新后重试"
            "identity_revision_required" -> "缺少有效身份版本，请刷新后重新确认"
            "share_confirmation_required" -> "共享身份需要明确确认"
            "browser_identity_limit" -> "账号内浏览器身份数量已达上限"
            "page_cleanup_failed" -> "旧任务页面未能安全注销，此身份已停止；请关闭后重开"
            "unauthorized" -> "登录已失效"
            "connection_failed" -> "无法连接服务器"
            else -> "浏览器操作失败：" + failure.code
        }
    }
}
