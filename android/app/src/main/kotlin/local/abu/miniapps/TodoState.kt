package local.abu.miniapps

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import local.abu.data.AppCatalogEntry
import local.abu.data.AppsClient
import local.abu.data.AppsException
import local.abu.data.TodoItem
import local.abu.data.TodoSnapshot
import local.abu.data.TodoUpdate
import java.io.IOException
import java.text.DateFormat
import java.util.Date
import java.util.UUID

internal interface TodoService {
    suspend fun catalog(token: String): AppCatalogEntry
    suspend fun download(token: String, version: String): TodoBundle
    suspend fun connect(token: String): TodoConnection
}

internal class ClientTodoService(private val client: AppsClient) : TodoService {
    override suspend fun catalog(token: String): AppCatalogEntry =
        client.catalog(token).apps.singleOrNull { it.id == TodoAppId } ?: throw AppsException("app_not_found")

    override suspend fun download(token: String, version: String): TodoBundle {
        val manifest = client.manifest(token, TodoAppId, version)
        requireTodoManifest(manifest, version)
        return TodoBundle(manifest, manifest.assets.associate { it.path to client.asset(token, manifest, it.path) })
    }

    override suspend fun connect(token: String): TodoConnection {
        val session = client.openSession(token, TodoAppId)
        return TodoConnection(client.getData(session)) { client.putData(session, it) }
    }
}

internal class TodoConnection(val snapshot: TodoSnapshot, val save: suspend (TodoUpdate) -> TodoSnapshot)

// Compose owns calls on the UI dispatcher. Network suspensions may outlive the current identity.
internal class TodoState(
    private val cache: TodoCache,
    private val service: TodoService,
    private val onUnauthorized: (String) -> Unit = {},
    val offlineOnly: Boolean = false,
) {
    var generation by mutableStateOf(0L)
        private set
    var viewing by mutableStateOf(false)
        private set
    var bundle by mutableStateOf<TodoBundle?>(null)
        private set
    var catalog by mutableStateOf<AppCatalogEntry?>(null)
        private set
    var preferred by mutableStateOf<String?>(null)
        private set
    var cachedVersions by mutableStateOf(emptyList<String>())
        private set
    var busy by mutableStateOf(false)
        private set
    var notice by mutableStateOf<String?>(null)
        private set
    var authRejected by mutableStateOf(false)
        private set
    var recoveredDraft by mutableStateOf<TodoCommand.Change?>(null)
        private set
    // The v3 editor mirrors an unsubmitted draft only in this identity's memory.
    private var editorDraft: TodoCommand.Draft? = null
    private var journal by mutableStateOf(TodoJournal())
    private var connection by mutableStateOf<TodoConnection?>(null)
    private var authorizedReadAfterConflict by mutableStateOf(false)
    private var cacheFault by mutableStateOf(false)
    private var savedMutation by mutableStateOf<String?>(null)
    private var token = ""
    private var identity = ""

    val hasToken get() = generation != 0L && token.isNotBlank()
    val snapshot get() = journal.timed?.snapshot
    val pending get() = journal.pending
    val offlineDraft get() = journal.offlineDraft
    val workingItems: List<TodoItem> get() = offlineDraft?.items ?: snapshot?.items.orEmpty()
    val writable get() = !busy && pending == null && offlineDraft == null && canContactData && snapshot?.revision != MaxTodoRevision
    val canEditOffline get() = hasToken && viewing && bundle != null && !busy && !authRejected && !cacheFault && !online && snapshot != null && pending == null && snapshot?.revision != MaxTodoRevision
    val hasOfflineConflict get() = offlineDraft != null && snapshot != null && (snapshot!!.revision != offlineDraft!!.baseSnapshot.revision || snapshot!!.items != offlineDraft!!.baseSnapshot.items)
    private val conflictResolvable: Boolean
        get() = hasToken && viewing && bundle != null && !authRejected && !cacheFault && online && snapshot != null &&
            (hasOfflineConflict || (pending?.conflict == true && authorizedReadAfterConflict))
    val canResolveConflict: Boolean
        get() = !busy && conflictResolvable
    val conflictBaseSnapshot: TodoSnapshot?
        get() = offlineDraft?.baseSnapshot ?: pending?.takeIf { it.conflict }?.offlineOrigin?.baseSnapshot
    val conflictCandidateItems: List<TodoItem>?
        get() = offlineDraft?.items ?: pending?.takeIf { it.conflict }?.update?.items
    val conflictEditCount: Int?
        get() = offlineDraft?.editCount ?: pending?.takeIf { it.conflict }?.offlineOrigin?.editCount
    val canSyncOfflineDraft get() = hasToken && viewing && bundle != null && !busy && !authRejected && !cacheFault && pending == null && offlineDraft != null
    val canRetry get() = !busy && canContactData && pending?.conflict == false
    val canRecoverDraft get() = !busy && authorizedReadAfterConflict && pending?.conflict == true && !cacheFault
    val online get() = connection != null
    private val canContactData get() = online && !authRejected && !cacheFault && bundle != null

    fun setToken(value: String) {
        if (value == token) return
        token = value
        generation++
        viewing = false
        busy = false
        authRejected = false
        recoveredDraft = null
        savedMutation = null
        cacheFault = false
        authorizedReadAfterConflict = false
        clearVisibleData()
        notice = null
        if (!hasToken) return
        identity = todoIdentity(value)
        loadLocal()
    }

    fun close() {
        viewing = false
    }

    suspend fun refreshCatalog() {
        if (offlineOnly) return
        perform { current ->
            val remote = service.catalog(current.token)
            current.check()
            cache.saveCatalog(current.identity, remote)
            if (authRejected) loadLocal()
            authRejected = false
            catalog = remote
        }
    }

    suspend fun open() {
        if (!hasToken || authRejected || (busy && viewing)) return
        val owner = generation
        viewing = true
        // A catalog refresh must not swallow an explicit first open.
        if (busy) {
            snapshotFlow { !busy || generation != owner || !viewing }.first { it }
            if (generation != owner || !viewing || authRejected) return
        }
        perform { current ->
            if (bundle == null) {
                val local = preferred ?: catalog?.currentVersion ?: cachedVersions.lastOrNull()
                val cached = local?.let { cache.bundle(current.identity, it) }
                    ?: TodoVersions.asReversed().firstNotNullOfOrNull { cache.bundle(current.identity, it) }
                if (cached != null) {
                    bundle = cached
                    preferred = cached.manifest.version
                    cachedVersions = (cachedVersions + cached.manifest.version).distinct().sorted()
                } else if (offlineOnly) {
                    notice = "当前账号在本机没有已验证的待办缓存，请返回恢复页重试连接。"
                    return@perform
                } else {
                    val remote = catalog ?: service.catalog(current.token).also {
                        current.check()
                        cache.saveCatalog(current.identity, it)
                        catalog = it
                    }
                    install(current, remote.currentVersion, force = false)
                }
            }
            if (offlineOnly) {
                connection = null
                authorizedReadAfterConflict = false
                if (snapshot == null) {
                    bundle = null
                    notice = "当前账号没有已确认的待办快照，无法在离线恢复模式编辑。"
                }
                return@perform
            }
            refreshData(current)
        }
    }

    suspend fun switchVersion(version: String, downloadAgain: Boolean = false) {
        if (offlineOnly || !hasToken || !viewing || pending != null || cacheFault || authRejected || version !in TodoVersions) return
        perform { current ->
            install(current, version, force = downloadAgain)
        }
    }

    suspend fun command(command: TodoCommand) {
        if (!viewing || bundle == null || authRejected) return
        if (offlineOnly) {
            if (command is TodoCommand.Draft && bundle?.manifest?.version == "v3" && pending == null) {
                editorDraft = command.takeUnless { it.id == null && it.text.isEmpty() }
            }
            return
        }
        when (command) {
            TodoCommand.Read -> Unit
            TodoCommand.Refresh -> perform { refreshData(it) }
            TodoCommand.Retry -> if (canRetry) perform { current -> confirm(current, checkNotNull(pending)) }
            TodoCommand.RecoverDraft -> if (canRecoverDraft) perform { current -> recover(current) }
            TodoCommand.ClearDraft -> if (!busy && pending == null) {
                recoveredDraft = null
                editorDraft = null
            }
            is TodoCommand.Draft -> if (bundle?.manifest?.version == "v3" && pending == null) {
                editorDraft = command.takeUnless { it.id == null && it.text.isEmpty() }
            }
            is TodoCommand.Change -> if (writable) perform { current -> submit(current, command) }
        }
    }

    fun pageState(theme: TodoTheme): String = buildJsonObject {
        if (bundle?.manifest?.version == "v3") {
            put("theme", theme.wire)
            val inFlight = when (val command = pending?.command) {
                is TodoCommand.Add -> TodoCommand.Draft(null, command.text)
                is TodoCommand.Edit -> TodoCommand.Draft(command.id, command.text)
                else -> null
            }
            (inFlight ?: editorDraft)?.let { draft ->
                putJsonObject("editorDraft") {
                    put("id", draft.id)
                    put("text", draft.text)
                }
            }
        }
        put("online", online)
        put("writable", writable)
        put("busy", busy)
        put("snapshotTime", journal.timed?.let { DateFormat.getDateTimeInstance().format(Date(it.timeMillis)) })
        put("notice", notice)
        put("retry", canRetry)
        put("recover", canRecoverDraft)
        put("pending", pending?.let { if (it.conflict) "conflict" else "unknown" })
        put("saved", savedMutation)
        put("draft", recoveredDraft?.let(::commandJson))
        val data = snapshot
        if (data != null) putJsonArray("items") {
            workingItems.forEach { item -> addJsonObject {
                put("id", item.id)
                put("text", item.text)
                put("done", item.done)
            } }
        }
    }.toString()

    /**
     * Applies an offline local edit (`Add`, `Edit`, `Toggle`, `Delete`) onto the durable per-identity
     * offline draft, merging consecutive offline edits against the original confirmed `baseSnapshot`.
     * Never invents a snapshot without a prior confirmed read, never overwrites an already-sent pending
     * write, and never makes network calls.
     */
    fun editOffline(command: TodoCommand.Change): Boolean {
        if (!canEditOffline) return false
        val confirmed = snapshot ?: return false
        val currentItems = workingItems
        val nextItems = applyTodoChange(currentItems, command) ?: return false
        val base = offlineDraft?.baseSnapshot ?: confirmed
        val nextDraft = TodoOfflineDraft(
            baseSnapshot = base,
            items = nextItems,
            updatedMillis = System.currentTimeMillis(),
            editCount = (offlineDraft?.editCount ?: 0) + 1,
        )
        return try {
            val nextJournal = journal.copy(offlineDraft = nextDraft)
            cache.saveData(identity, nextJournal)
            journal = nextJournal
            notice = "已保存到本机离线草稿（未同步到后台，共 ${nextDraft.editCount} 次本地修改）。"
            true
        } catch (_: IOException) {
            cacheFault = true
            notice = LocalFault
            false
        } catch (_: IllegalArgumentException) {
            notice = "本机离线草稿校验未通过，未写入。"
            false
        }
    }

    /**
     * Explicitly confirms syncing a non-conflicting offline draft to the server.
     * Promotes `offlineDraft` atomically to `pending` (with one durable `mutationId` and `baseRevision`)
     * before sending so a lost network receipt can be retried idempotently without duplicates.
     */
    suspend fun confirmSyncOfflineDraft() {
        if (offlineOnly) return
        perform { current ->
            val conn = connection ?: run {
                notice = "尚未连接到后台，请先刷新建立连接后再同步。"
                return@perform
            }
            val draft = offlineDraft ?: return@perform
            val remote = snapshot ?: return@perform
            if (pending != null || cacheFault) return@perform
            if (remote.revision != draft.baseSnapshot.revision || remote.items != draft.baseSnapshot.items) {
                notice = "服务端数据已变化（修订 ${remote.revision}），请先在冲突对照中决定保留远端、保留本机或合并提交。"
                return@perform
            }
            val summaryCommand = TodoCommand.Add(draft.items.firstOrNull()?.text ?: "offline-sync")
            val request = PendingTodo(
                update = TodoUpdate(UUID.randomUUID().toString(), remote.revision, draft.items),
                command = summaryCommand,
                conflict = false,
                offlineOrigin = TodoOfflineOrigin(draft.baseSnapshot, draft.editCount),
            )
            persist(current, journal.copy(pending = request, offlineDraft = null))
            confirm(current, request)
        }
    }

    /** Explicitly discards local offline draft / conflicted pending write and keeps remote confirmed data (0 writes). */
    fun resolveConflictKeepRemote(): Boolean {
        if (!canResolveConflict) return false
        return try {
            val next = journal.copy(pending = null, offlineDraft = null)
            cache.saveData(identity, next)
            journal = next
            authorizedReadAfterConflict = false
            recoveredDraft = null
            notice = "已保留服务端最新数据，本机草稿已丢弃。"
            true
        } catch (_: IOException) {
            cacheFault = true
            notice = LocalFault
            false
        }
    }

    /**
     * Explicitly resolves a conflict (Keep Local or Merged items) by minting a fresh `mutationId`
     * against the latest confirmed `snapshot.revision`. Preserves the original offline `baseSnapshot`
     * across repeated 409 conflicts without forging a base for ordinary online writes.
     */
    suspend fun resolveConflictSaveItems(resolvedItems: List<TodoItem>) = perform { current ->
        if (!conflictResolvable) {
            notice = "请先刷新获取服务端最新数据，再确认提交冲突解决方案。"
            return@perform
        }
        val remote = checkNotNull(snapshot)
        if (remote.revision >= MaxTodoRevision) {
            notice = "已达到修订上限，无法继续写入。"
            return@perform
        }
        if (!validTodoItems(resolvedItems)) {
            notice = "每条待办需为 1–200 个字符，列表最多保留 100 项。"
            return@perform
        }
        val preservedOrigin = offlineDraft?.let { TodoOfflineOrigin(it.baseSnapshot, it.editCount) }
            ?: pending?.offlineOrigin
        val summaryCommand = TodoCommand.Add(resolvedItems.firstOrNull()?.text ?: "conflict-resolved")
        val request = PendingTodo(
            update = TodoUpdate(UUID.randomUUID().toString(), remote.revision, resolvedItems.toList()),
            command = summaryCommand,
            conflict = false,
            offlineOrigin = preservedOrigin,
        )
        persist(current, journal.copy(pending = request, offlineDraft = null))
        authorizedReadAfterConflict = false
        confirm(current, request)
    }

    private fun applyTodoChange(source: List<TodoItem>, command: TodoCommand.Change): List<TodoItem>? {
        val items = source.toMutableList()
        when (command) {
            is TodoCommand.Add -> {
                if (!validTodoText(command.text) || items.size == 100) {
                    notice = "每条待办需为 1–200 个字符，列表最多保留 100 项。"
                    return null
                }
                items += TodoItem(UUID.randomUUID().toString(), command.text, false)
            }
            is TodoCommand.Edit, is TodoCommand.Toggle, is TodoCommand.Delete -> {
                val id = when (command) {
                    is TodoCommand.Edit -> command.id
                    is TodoCommand.Toggle -> command.id
                    is TodoCommand.Delete -> command.id
                }
                val index = items.indexOfFirst { it.id == id }
                if (index == -1) {
                    notice = "找不到这条待办，请刷新后再修改。"
                    return null
                }
                val row = items[index]
                when (command) {
                    is TodoCommand.Edit -> {
                        if (!validTodoText(command.text)) {
                            notice = "每条待办需为 1–200 个字符。"
                            return null
                        }
                        items[index] = row.copy(text = command.text)
                    }
                    is TodoCommand.Toggle -> items[index] = row.copy(done = command.done)
                    is TodoCommand.Delete -> items.removeAt(index)
                }
            }
        }
        return items.toList()
    }

    private suspend fun install(current: Request, version: String, force: Boolean) {
        val next = (if (force) null else cache.bundle(current.identity, version)) ?: service.download(current.token, version).also {
            current.check()
            requireTodoManifest(it.manifest, version)
            cache.saveBundle(current.identity, it)
        }
        current.check()
        cache.prefer(current.identity, version)
        bundle = next
        preferred = version
        cachedVersions = (cachedVersions + version).distinct().sorted()
    }

    private suspend fun refreshData(current: Request) {
        connection = null
        authorizedReadAfterConflict = false
        val remote = service.connect(current.token)
        current.check()
        if (cacheFault) return
        persist(current, journal.copy(timed = TimedTodo(remote.snapshot, System.currentTimeMillis())))
        connection = remote
        authorizedReadAfterConflict = pending?.conflict == true
        val draft = journal.offlineDraft
        val conflicted = journal.pending?.takeIf { it.conflict }
        if (draft != null) {
            notice = if (remote.snapshot.revision != draft.baseSnapshot.revision || remote.snapshot.items != draft.baseSnapshot.items) {
                "服务端数据已更新至修订 ${remote.snapshot.revision}，与本机离线草稿（基准修订 ${draft.baseSnapshot.revision}）存在冲突，请核对后选择处理方式。"
            } else {
                "已连接后台，服务端数据未变化；请核对后点击「同步到后台」提交本机离线草稿。"
            }
        } else if (conflicted != null) {
            val baseNote = conflicted.offlineOrigin?.let { "原基准（修订 ${it.baseSnapshot.revision}）与" }.orEmpty()
            notice = "上次提交与服务端最新修订 ${remote.snapshot.revision} 冲突；${baseNote}您的候选内容已保留，请进入三方对照处理。"
        }
    }

    private suspend fun submit(current: Request, command: TodoCommand.Change) {
        val before = checkNotNull(snapshot)
        val items = applyTodoChange(before.items, command) ?: return
        val request = PendingTodo(TodoUpdate(UUID.randomUUID().toString(), before.revision, items), command)
        persist(current, journal.copy(pending = request))
        if (command is TodoCommand.Add || command is TodoCommand.Edit) recoveredDraft = null
        confirm(current, request)
    }

    private suspend fun confirm(current: Request, request: PendingTodo) {
        val conn = checkNotNull(connection)
        // A cancelled write must also drop the writable session; the journal is already durable.
        connection = null
        val saved = try {
            conn.save(request.update)
        } catch (failure: AppsException) {
            current.check()
            if (!failure.writeOutcomeUnknown && (failure.statusCode == 409 ||
                    failure.code == "invalid_data" || failure.code == "body_too_large")) {
                persist(current, journal.copy(pending = request.copy(conflict = true)))
            }
            throw failure
        }
        current.check()
        require(saved.revision == request.update.baseRevision + 1 && saved.items == request.update.items)
        persist(current, TodoJournal(TimedTodo(saved, System.currentTimeMillis())))
        connection = conn
        if (request.command is TodoCommand.Add || request.command is TodoCommand.Edit) {
            editorDraft = null
            savedMutation = request.update.mutationId
        }
        notice = "已保存到后台。"
    }

    private fun recover(current: Request) {
        val change = checkNotNull(pending).command
        persist(current, journal.copy(pending = null))
        if (change is TodoCommand.Add || change is TodoCommand.Edit) editorDraft = null
        recoveredDraft = when (change) {
            is TodoCommand.Add -> change
            is TodoCommand.Edit -> {
                if (snapshot?.items?.any { it.id == change.id } == true) change else TodoCommand.Add(change.text)
            }
            else -> null
        }
        authorizedReadAfterConflict = false
        notice = if (recoveredDraft != null) "已恢复草稿，请核对最新待办再决定是否保存。" else "已读取最新记录。此次操作未提交。"
    }

    private fun persist(current: Request, next: TodoJournal) {
        cache.saveData(current.identity, next)
        journal = next
    }

    private fun loadLocal() {
        catalog = cache.catalog(identity)
        preferred = cache.preferred(identity)
        cachedVersions = TodoVersions.filter { cache.bundle(identity, it) != null }
        try {
            journal = cache.data(identity)
            cacheFault = false
        } catch (_: IOException) {
            cacheFault = true
            notice = LocalFault
        }
    }

    private fun clearVisibleData() {
        bundle = null
        catalog = null
        preferred = null
        cachedVersions = emptyList()
        journal = TodoJournal()
        editorDraft = null
        connection = null
    }

    private suspend fun perform(action: suspend (Request) -> Unit) {
        if (!hasToken || busy) return
        val current = Request(generation, token, identity)
        busy = true
        notice = null
        try {
            action(current)
            if (cacheFault && current.active()) notice = LocalFault
        } catch (failure: AppsException) {
            if (current.active()) {
                connection = null
                val denied = failure.statusCode == 401 && failure.code != "invalid_app_token"
                if (denied || failure.code == "unauthorized") {
                    clearVisibleData()
                    recoveredDraft = null
                    savedMutation = null
                    authorizedReadAfterConflict = false
                    authRejected = true
                    onUnauthorized(current.token)
                }
                notice = when (if (denied) "unauthorized" else failure.code) {
                    "unauthorized" -> "登录已失效或凭证无效，请重新登录。"
                    "invalid_app_token", "app_scope_mismatch" -> "小程序会话已失效。请刷新数据重新连接。"
                    "revision_conflict", "mutation_conflict", "revision_limit" -> "服务器数据已变化或达到修订上限。请先刷新，草稿已保留。"
                    "storage_unavailable" -> "后台待办存储不可用；有快照时只能查看。"
                    "asset_integrity", "invalid_response" -> "未能验证下载或后台响应；没有替换已验证页面。"
                    "app_not_found" -> "开发服务未提供个人待办，请核对后台版本。"
                    "invalid_data", "body_too_large" -> "服务器未接受此操作。请刷新后核对草稿。"
                    else -> "暂未连接到小程序服务。若有快照，可离线查看。"
                }
            }
        } catch (_: IOException) {
            if (current.active()) {
                connection = null
                notice = LocalFault
            }
        } catch (_: IllegalArgumentException) {
            if (current.active()) {
                connection = null
                notice = "未能验证小程序数据或资源；没有替换已验证页面。"
            }
        } finally {
            if (current.active()) busy = false
        }
    }

    private inner class Request(val generation: Long, val token: String, val identity: String) {
        fun active() = generation == this@TodoState.generation
        suspend fun check() {
            currentCoroutineContext().ensureActive()
            if (!active()) throw StaleTodoRequest
        }
    }

    private companion object {
        const val LocalFault = "待办本地缓存不可用。为避免丢失未确认写入，暂时不能修改。"
    }
}

private object StaleTodoRequest : kotlinx.coroutines.CancellationException()

internal fun commandJson(command: TodoCommand.Change): String = buildJsonArray {
    when (command) {
        is TodoCommand.Add -> { add("add"); add(command.text) }
        is TodoCommand.Edit -> { add("edit"); add(command.id); add(command.text) }
        is TodoCommand.Toggle -> { add("toggle"); add(command.id); add(command.done) }
        is TodoCommand.Delete -> { add("delete"); add(command.id) }
    }
}.toString()
