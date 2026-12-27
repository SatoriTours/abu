package local.abu.ui.model

import androidx.compose.runtime.*
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import local.abu.data.*
import local.abu.miniapps.*

internal enum class GenerationAction { NEW, UPDATE, SUGGEST }
internal data class GenerationForm(
    val action: GenerationAction,
    val botId: String?,
    val target: GeneratedApp? = null,
    val name: String = "",
    val request: String = "",
    val chatContext: ChatDistillationContext? = null,
    val selectedTurnIds: Set<String> = emptySet(),
    val requestEdited: Boolean = false,
    val trimmedFromCodePoints: Int? = null,
)
internal sealed interface CatalogRefreshResult {
    /** The catalog request completed for this identity and its installed list is authoritative. */
    data class Authoritative(val apps: List<GeneratedApp>) : CatalogRefreshResult
    /** Busy, offline, unauthorized, failed or retired: never used to clear remembered tools. */
    data object NotAuthoritative : CatalogRefreshResult
}

internal sealed interface GeneratedRoute {
    data object Center : GeneratedRoute
    data class Form(val form: GenerationForm) : GeneratedRoute
    data class Job(val id: String) : GeneratedRoute
    data class Versions(val app: GeneratedApp) : GeneratedRoute
    data class View(val appId: String, val title: String, val previewJob: String? = null, val cached: Boolean = false) : GeneratedRoute
}

internal data class GeneratedRepairReview(
    val source: GeneratedJob,
    val reason: DraftRepairReason,
    val retryId: String?,
)

internal class GeneratedUiState(
    private val client: GeneratedAppsClient?,
    val token: String,
    root: File,
    private val offlineEntries: GeneratedOfflineEntries,
    private val onUnauthorized: (String) -> Unit = {},
    val offlineOnly: Boolean = false,
    private val repairStore: PendingSendStore = PendingSendStore(root.resolve("repair-receipts"), "", "", token),
) {
    init {
        require(offlineOnly || client != null) { "GeneratedAppsClient is required unless offlineOnly=true" }
    }
    private val networkClient: GeneratedAppsClient
        get() = requireNotNull(client) { "Network client unavailable in offline-only mode" }
    private var alive = true
    private val cache = GeneratedCache(root)
    private val identity = todoIdentity(token)
    var route: GeneratedRoute by mutableStateOf(GeneratedRoute.Center)
        private set
    var page by mutableStateOf<GeneratedPageState?>(null)
        private set
    var apps by mutableStateOf(emptyList<GeneratedApp>())
        private set
    var cached by mutableStateOf(emptyList<GeneratedApp>())
        private set
    var jobs by mutableStateOf(emptyList<GeneratedJobSummary>())
        private set
    var jobsNextBefore by mutableStateOf<String?>(null)
        private set
    var loadingOlderJobs by mutableStateOf(false)
        private set
    var loadOlderJobsError by mutableStateOf<String?>(null)
        private set
    private val visitedJobCursors = mutableSetOf<String>()
    var job by mutableStateOf<GeneratedJob?>(null)
        private set
    var modelConfigured by mutableStateOf<Boolean?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var notice by mutableStateOf<String?>(null)
        private set
    var renderingFailed by mutableStateOf(false)
        private set
    var denial by mutableStateOf(false)
        private set
    var discardedDocument by mutableStateOf<String?>(null)
        private set
    var previewSeen by mutableStateOf(false)
        private set
    var pendingFormReplace by mutableStateOf<PendingFormReplace?>(null)
        private set
    var repairReview by mutableStateOf<GeneratedRepairReview?>(null)
        private set
    var draftProgress by mutableStateOf<DraftProgressState?>(null)
        private set
    private var progressWatchJob: Job? = null
    private var progressWatchId: String? = null
    val retryGate = GeneratedRetryGate()
    private val themeRemount = GeneratedThemeRemount()
    val canGoBack get() = (!busy || themeRemount.running) && !generation.busy && !publication.busy
    val needsDiscardFormConfirmation: Boolean
        get() {
            val form = (route as? GeneratedRoute.Form)?.form ?: return false
            return generation.pending == null &&
                (form.request.isNotEmpty() || form.action == GenerationAction.NEW && form.name.isNotEmpty())
        }
    val hasToken get() = token.isNotBlank()
    val hasMoreJobs get() = jobsNextBefore != null
    val canLoadOlderJobs get() = alive && hasToken && !busy && hasMoreJobs

    fun visibleJobs(authorBotId: String?): List<GeneratedJobSummary> =
        jobs.asReversed().filter { authorBotId == null || it.botId == authorBotId }
    val runtime = GeneratedRuntimeState(
        if (offlineOnly) OfflineOnlyGeneratedRuntimeSource else GeneratedRuntimeNetwork(networkClient, token),
        root,
        token,
        identityStillActive = { alive },
        changed = { page = it },
    )
    val generation = GeneratedRequests { request ->
        if (offlineOnly) throw GeneratedAppsException("offline_recovery_only")
        when (request) {
            is GenerationRequest.Draft -> networkClient.createDraft(token, request.input)
            is GenerationRequest.Proposal -> networkClient.propose(token, request.appId, request.input)
        }.also { current() }.summary
    }
    val publication = GeneratedPublications { request ->
        if (offlineOnly) throw GeneratedAppsException("offline_recovery_only")
        when (request) {
            is PublicationIntent.Publish -> networkClient.publish(token, request.jobId, request.hash, request.version, request.revision)
            is PublicationIntent.Activate -> networkClient.activate(token, request.appId, request.id, request.version, request.revision)
        }.also { current(); require(it.appId == request.appId) }
    }

    fun retire() {
        alive = false
        repairReview = null
        stopDraftProgress()
        pendingFormReplace = null
        themeRemount.cancel()
        generation.retire()
        publication.retire()
        retryGate.lock()
        runtime.retire()
    }

    fun center() {
        if (busy || generation.busy || publication.busy) return
        stopDraftProgress()
        pendingFormReplace = null
        leavePage()
        route = GeneratedRoute.Center
        notice = null
    }

    fun back() {
        if (!canGoBack) return
        val from = route
        val original = (from as? GeneratedRoute.View)?.previewJob
        stopDraftProgress()
        pendingFormReplace = null
        leavePage()
        route = if (original != null) GeneratedRoute.Job(original) else GeneratedRoute.Center
        notice = null
    }

    fun start(
        action: GenerationAction,
        botId: String?,
        target: GeneratedApp? = null,
        chatContext: ChatDistillationContext? = null,
        focusedMessageId: String? = null,
    ) {
        if (!hasToken || busy || generation.pending != null) return
        stopDraftProgress()
        pendingFormReplace = null
        leavePage()
        notice = null
        val scopedContext = chatContext?.takeIf {
            action != GenerationAction.SUGGEST && it.matches(identity, botId) && it.turns.isNotEmpty()
        }
        val selectedIds = if (scopedContext != null) {
            selectInitialDistillationTurnIds(scopedContext, action, target?.name, focusedMessageId)
        } else {
            emptySet()
        }
        val initialRequest = if (scopedContext != null) {
            composeDistilledRequest(scopedContext, selectedIds, action, target?.name)
        } else {
            ""
        }
        route = GeneratedRoute.Form(
            GenerationForm(
                action = action,
                botId = botId,
                target = target,
                name = target?.name.orEmpty(),
                request = initialRequest,
                chatContext = scopedContext,
                selectedTurnIds = selectedIds,
                requestEdited = false,
                trimmedFromCodePoints = null,
            ),
        )
    }

    fun redo(previous: GeneratedJob) {
        val summary = previous.summary
        val action = when {
            summary.kind == "proposal" -> GenerationAction.SUGGEST
            previous.baseVersion != 0 -> GenerationAction.UPDATE
            else -> GenerationAction.NEW
        }
        val app = apps.firstOrNull { it.id == summary.appId }
        if (action != GenerationAction.NEW && app == null) {
            notice = "目标应用暂不可用。请先返回刷新应用中心。"
            return
        }
        start(action, summary.botId, app, chatContext = null)
        val form = (route as? GeneratedRoute.Form)?.form ?: return
        setForm(form.copy(name = summary.name ?: form.name, request = previous.request, requestEdited = true))
    }

    fun setForm(value: GenerationForm) {
        if (route is GeneratedRoute.Form && generation.pending == null && !busy && !generation.busy) {
            pendingFormReplace = null
            val sanitized = if (value.chatContext != null &&
                (!value.chatContext.matches(identity, value.botId) || value.action == GenerationAction.SUGGEST)
            ) {
                value.copy(chatContext = null, selectedTurnIds = emptySet())
            } else {
                value
            }
            route = GeneratedRoute.Form(sanitized)
        }
    }

    fun toggleDistillationTurn(messageId: String) =
        requestFormReplace(PendingFormReplace.ToggleTurn(messageId))

    fun selectAllDistillationTurns() =
        requestFormReplace(PendingFormReplace.SelectAll)

    fun clearDistillationSelection() =
        requestFormReplace(PendingFormReplace.ClearSelection)

    fun restoreDistilledRequest() =
        requestFormReplace(PendingFormReplace.RestoreSelected)

    fun switchFormMode(action: GenerationAction, target: GeneratedApp? = null) {
        if (action == GenerationAction.SUGGEST) return
        val resolvedTarget = if (action == GenerationAction.UPDATE) target else null
        requestFormReplace(PendingFormReplace.SwitchMode(action, resolvedTarget))
    }

    fun trimFormRequest() =
        requestFormReplace(PendingFormReplace.TrimToLimit)

    fun cancelFormReplace() {
        pendingFormReplace = null
    }

    fun confirmFormReplace() {
        val action = pendingFormReplace ?: return
        pendingFormReplace = null
        applyFormReplace(action)
    }

    private fun hasManualRequestToProtect(form: GenerationForm): Boolean = form.requestEdited

    private fun isActionApplicable(form: GenerationForm, action: PendingFormReplace): Boolean {
        val scoped = form.chatContext?.takeIf { it.matches(identity, form.botId) }
        return when (action) {
            is PendingFormReplace.ToggleTurn ->
                scoped != null && scoped.turns.any { it.messageId == action.messageId }
            PendingFormReplace.SelectAll ->
                scoped != null && scoped.turns.isNotEmpty() &&
                    (form.selectedTurnIds.size < scoped.turns.size || hasManualRequestToProtect(form))
            PendingFormReplace.ClearSelection ->
                scoped != null && (form.selectedTurnIds.isNotEmpty() || form.request.isNotEmpty())
            PendingFormReplace.RestoreSelected ->
                scoped != null && form.selectedTurnIds.isNotEmpty() &&
                    (form.requestEdited || form.trimmedFromCodePoints != null)
            PendingFormReplace.TrimToLimit ->
                codePointLength(form.request) > GENERATED_REQUEST_MAX_CODE_POINTS
            is PendingFormReplace.SwitchMode ->
                action.action != GenerationAction.SUGGEST &&
                    (action.action != GenerationAction.UPDATE || action.target != null) &&
                    (action.action != form.action || action.target != form.target)
        }
    }

    private fun requestFormReplace(action: PendingFormReplace) {
        if (generation.pending != null || busy || generation.busy) return
        val form = (route as? GeneratedRoute.Form)?.form ?: return
        if (!isActionApplicable(form, action)) return
        if (hasManualRequestToProtect(form)) {
            pendingFormReplace = action
        } else {
            applyFormReplace(action)
        }
    }

    private fun applyFormReplace(action: PendingFormReplace) {
        val form = (route as? GeneratedRoute.Form)?.form ?: return
        if (!isActionApplicable(form, action)) return
        val context = form.chatContext?.takeIf { it.matches(identity, form.botId) }
        val updated = when (action) {
            is PendingFormReplace.ToggleTurn -> {
                val ctx = context ?: return
                val nextSelected = if (action.messageId in form.selectedTurnIds) {
                    form.selectedTurnIds - action.messageId
                } else {
                    form.selectedTurnIds + action.messageId
                }
                form.copy(
                    selectedTurnIds = nextSelected,
                    request = composeDistilledRequest(ctx, nextSelected, form.action, form.target?.name),
                    requestEdited = false,
                    trimmedFromCodePoints = null,
                )
            }
            PendingFormReplace.SelectAll -> {
                val ctx = context ?: return
                val allIds = ctx.turns.mapTo(LinkedHashSet()) { it.messageId }
                form.copy(
                    selectedTurnIds = allIds,
                    request = composeDistilledRequest(ctx, allIds, form.action, form.target?.name),
                    requestEdited = false,
                    trimmedFromCodePoints = null,
                )
            }
            PendingFormReplace.ClearSelection -> {
                if (context == null) return
                form.copy(
                    selectedTurnIds = emptySet(),
                    request = "",
                    requestEdited = false,
                    trimmedFromCodePoints = null,
                )
            }
            PendingFormReplace.RestoreSelected -> {
                val ctx = context ?: return
                form.copy(
                    request = composeDistilledRequest(ctx, form.selectedTurnIds, form.action, form.target?.name),
                    requestEdited = false,
                    trimmedFromCodePoints = null,
                )
            }
            PendingFormReplace.TrimToLimit -> {
                val trimmed = trimRequestToLimit(form.request, GENERATED_REQUEST_MAX_CODE_POINTS)
                if (!trimmed.wasTrimmed) return
                form.copy(
                    request = trimmed.text,
                    requestEdited = true,
                    trimmedFromCodePoints = trimmed.originalCodePoints,
                )
            }
            is PendingFormReplace.SwitchMode -> {
                val resolvedTarget = if (action.action == GenerationAction.UPDATE) action.target else null
                val rebuildFromQuotes = context != null && form.selectedTurnIds.isNotEmpty()
                val nextRequest = if (rebuildFromQuotes) {
                    composeDistilledRequest(context, form.selectedTurnIds, action.action, resolvedTarget?.name)
                } else {
                    form.request
                }
                // Preserve form.name across NEW <-> UPDATE switches so the user's NEW app name is never lost.
                form.copy(
                    action = action.action,
                    target = resolvedTarget,
                    request = nextRequest,
                    requestEdited = if (rebuildFromQuotes) false else form.requestEdited,
                    trimmedFromCodePoints = if (rebuildFromQuotes) null else form.trimmedFromCodePoints,
                )
            }
        }
        setForm(updated)
    }

    fun canGenerate(form: GenerationForm) = modelConfigured != false && !busy && !generation.busy &&
        generation.pending == null && pendingFormReplace == null && form.botId != null &&
        validText(form.request, GENERATED_REQUEST_MAX_CODE_POINTS) &&
        (form.action == GenerationAction.NEW && validText(form.name, GENERATED_NAME_MAX_CODE_POINTS) || form.target != null)

    suspend fun refreshCenter(): CatalogRefreshResult {
        if (offlineOnly) return CatalogRefreshResult.NotAuthoritative
        val installed = operation {
            var list: List<GeneratedApp> = emptyList()
            try {
                list = networkClient.catalog(token)
                current()
                denial = false
                apps = list
                val previous = withContext(Dispatchers.IO) { offlineEntries.load(identity) }
                current()
                cached = previous.filter { old -> list.any { it.id == old.id } }
            } catch (e: GeneratedAppsException) {
                current()
                if (e.code != "unauthorized" && e.statusCode != 401) {
                    cached = withContext(Dispatchers.IO) { offlineEntries.load(identity) }
                }
                throw e
            }
            val saved = networkClient.jobsPage(token, null)
            current()
            jobs = saved.jobs
            jobsNextBefore = saved.nextBefore
            visitedJobCursors.clear()
            modelConfigured = saved.modelConfigured
            list
        }
        return if (installed != null && !denial && alive && hasToken) {
            CatalogRefreshResult.Authoritative(installed)
        } else {
            CatalogRefreshResult.NotAuthoritative
        }
    }

    suspend fun loadOlderJobs(): Int {
        if (offlineOnly) return 0
        return operation {
            val cursor = jobsNextBefore ?: return@operation 0
            loadingOlderJobs = true
            loadOlderJobsError = null
            try {
                val page = networkClient.jobsPage(token, cursor)
                current()
                visitedJobCursors.add(cursor)
                val existingIds = jobs.mapTo(HashSet()) { it.id }
                val fresh = page.jobs.filter { it.id !in existingIds }.distinctBy { it.id }
                if (fresh.isNotEmpty()) {
                    jobs = fresh + jobs
                }
                modelConfigured = page.modelConfigured
                val candidateNext = page.nextBefore
                jobsNextBefore = if (fresh.isEmpty() || candidateNext == null || candidateNext == cursor || candidateNext in visitedJobCursors) {
                    null
                } else {
                    candidateNext
                }
                fresh.size
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                current()
                val api = e as? GeneratedAppsException
                val unauthorized = api?.code == "unauthorized" || api?.statusCode == 401 && api.code != "invalid_app_token"
                if (!unauthorized) {
                    loadOlderJobsError = generatedError(e)
                }
                throw e
            } finally {
                loadingOlderJobs = false
            }
        } ?: 0
    }

    suspend fun submit(form: GenerationForm) {
        if (offlineOnly) return
        operation {
            if (generation.pending != null || pendingFormReplace != null || !inputsValid(form)) return@operation
            val bot = requireNotNull(form.botId)
            val app = form.target
            val id = uuid()
            val request = when (form.action) {
                GenerationAction.NEW -> GenerationRequest.Draft(DraftRequest(id, bot, "gen-${uuid()}", form.name, form.request, 0))
                GenerationAction.UPDATE -> {
                    requireNotNull(app)
                    checkVersionChange(app.id)
                    GenerationRequest.Draft(DraftRequest(id, bot, app.id, app.name, form.request, app.currentVersion))
                }
                GenerationAction.SUGGEST -> {
                    requireNotNull(app)
                    checkVersionChange(app.id)
                    val data = networkClient.data(networkClient.openSession(token, app.id))
                    current()
                    GenerationRequest.Proposal(app.id, ProposalRequest(id, bot, form.request, data.revision))
                }
            }
            generation.send(request)?.let { jumpToJob(it) }
        }
    }

    suspend fun retryGeneration() {
        if (offlineOnly) return
        operation { generation.retry()?.let { jumpToJob(it) } }
    }

    private fun inputsValid(form: GenerationForm) = modelConfigured != false && form.botId != null &&
        validText(form.request,4000) && (form.action != GenerationAction.NEW || validText(form.name,80))

    suspend fun seeJob(id: String) {
        if (offlineOnly) return
        operation {
            stopDraftProgress(keepJobId = id)
            repairReview = null
            leavePage()
            route = GeneratedRoute.Job(id)
            if (job?.summary?.id != id) job = null
            loadJob(id)
            if (job?.summary?.id == id && job?.summary?.status in TERMINAL_JOB_STATUSES) {
                stopDraftProgress(onlyJobId = id)
            }
        }
    }

    suspend fun inspectRepair(id: String) {
        if (offlineOnly) return
        val shown = route as? GeneratedRoute.Job ?: return
        val source = job?.takeIf { it.summary.id == id && it.summary.kind == "draft" && it.summary.status == "failed" }
            ?: return
        if (shown.id != id) return
        operation {
            repairReview = null
            val reason = networkClient.draftRepairReason(token, id)
            current()
            if (route === shown && job == source) {
                val pending = storedRepair(source)
                repairReview = GeneratedRepairReview(source, reason, pending?.id)
            }
        }
    }

    fun dismissRepair(expected: GeneratedRepairReview) {
        if (repairReview === expected) repairReview = null
    }

    suspend fun confirmRepair(expected: GeneratedRepairReview) {
        if (offlineOnly) return
        val shown = route as? GeneratedRoute.Job ?: return
        val source = expected.source
        val original = source.summary
        fun isCurrentReview() = route === shown && shown.id == original.id && job == source && repairReview === expected
        operation {
            if (!isCurrentReview()) return@operation
            val stored = storedRepair(source)
            if (stored?.id != expected.retryId) {
                repairReview = null
                throw GeneratedAppsException("repair_review_changed")
            }
            if (stored == null) checkVersionChange(original.appId)
            current()
            if (!isCurrentReview()) return@operation
            val ticket = stored ?: PendingSend(uuid(), original.id).also {
                replaceRepair(source, null, it)
            }
            val repaired = try {
                networkClient.repairDraft(token, source, ticket.id)
            } catch (e: CancellationException) {
                if (alive && isCurrentReview()) repairReview = expected.copy(retryId = ticket.id)
                throw e
            } catch (e: Exception) {
                current()
                if (!isCurrentReview()) return@operation
                val api = e as? GeneratedAppsException
                if (api?.statusCode?.let { it in 400..499 } == true && api.code !in setOf("http_error", "response_too_large")) {
                    repairReview = null
                    replaceRepair(source, ticket, null)
                    throw e
                }
                repairReview = expected.copy(retryId = ticket.id)
                throw GeneratedAppsException("repair_unconfirmed")
            }
            current()
            if (!isCurrentReview()) return@operation
            replaceRepair(source, ticket, null)
            repairReview = null
            stopDraftProgress()
            route = GeneratedRoute.Job(repaired.summary.id)
            updateJob(repaired)
        }
    }

    private fun storedRepair(source: GeneratedJob): PendingSend? = try {
        repairStore.read(source.summary.botId, source.summary.id)?.also {
            require(it.text == source.summary.id && it.id != source.summary.id)
        }
    } catch (_: Exception) {
        throw GeneratedAppsException("repair_receipt_unavailable")
    }

    private fun replaceRepair(source: GeneratedJob, before: PendingSend?, after: PendingSend?) {
        try {
            repairStore.replace(source.summary.botId, source.summary.id, before, after)
        } catch (_: Exception) {
            throw GeneratedAppsException("repair_receipt_unavailable")
        }
    }

    suspend fun cancel(id: String) {
        if (offlineOnly) return
        operation {
            val result = networkClient.cancel(token, id)
            current()
            updateJob(result)
            if (result.summary.status in TERMINAL_JOB_STATUSES) {
                stopDraftProgress(onlyJobId = id)
            }
        }
    }

    fun stopDraftProgress(onlyJobId: String? = null, keepJobId: String? = null) {
        val activeId = progressWatchId
        if (keepJobId != null && activeId == keepJobId) {
            if (draftProgress?.jobId != keepJobId) draftProgress = null
            return
        }
        if (onlyJobId != null && activeId != null && activeId != onlyJobId) {
            if (draftProgress?.jobId == onlyJobId) draftProgress = null
            return
        }
        val activeJob = progressWatchJob
        progressWatchJob = null
        progressWatchId = null
        activeJob?.cancel()
        if (onlyJobId == null || draftProgress?.jobId == onlyJobId) {
            draftProgress = null
        }
    }

    /**
     * Subscribes once to the read-only SSE progress stream for a foreground-visible non-terminal
     * draft job. Never sets [busy], never blocks cancel/refresh, and verifies final hash/manifest
     * via one GET detail read on terminal events before preview can be enabled.
     */
    suspend fun observeDraftProgress(id: String) {
        if (offlineOnly || !alive || !hasToken) return
        if ((route as? GeneratedRoute.Job)?.id != id) return
        val summary = job?.takeIf { it.summary.id == id }?.summary ?: jobs.firstOrNull { it.id == id }
        if (summary?.kind != "draft") return
        if (summary.status in TERMINAL_JOB_STATUSES) return
        if (progressWatchId == id && progressWatchJob?.isActive == true) return

        stopDraftProgress(keepJobId = id)
        draftProgress = DraftProgressState(jobId = id, phase = null, streamStatus = DraftProgressStreamStatus.CONNECTING)

        coroutineScope {
            val watch = launch(start = CoroutineStart.LAZY) {
                try {
                    val outcome = networkClient.watchDraftProgress(token, id) { phase ->
                        current()
                        if ((route as? GeneratedRoute.Job)?.id != id) {
                            throw CancellationException("Left draft job detail")
                        }
                        draftProgress = DraftProgressState(
                            jobId = id,
                            phase = phase,
                            streamStatus = if (phase.terminal) DraftProgressStreamStatus.ENDED_TERMINAL else DraftProgressStreamStatus.LIVE,
                            verifyingTerminal = phase.terminal,
                        )
                    }
                    current()
                    if ((route as? GeneratedRoute.Job)?.id != id) return@launch
                    when (outcome) {
                        DraftProgressStreamOutcome.TERMINAL -> {
                            draftProgress = draftProgress?.copy(
                                streamStatus = DraftProgressStreamStatus.ENDED_TERMINAL,
                                verifyingTerminal = true,
                            )
                            try {
                                val verified = networkClient.job(token, id)
                                current()
                                if ((route as? GeneratedRoute.Job)?.id != id) return@launch
                                updateJob(verified)
                                draftProgress = draftProgress?.copy(verifyingTerminal = false)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                current()
                                val api = e as? GeneratedAppsException
                                if (api?.code == "unauthorized" || (api?.statusCode == 401 && api.code != "invalid_app_token")) {
                                    applyUnauthorized(api)
                                } else {
                                    draftProgress = draftProgress?.copy(
                                        verifyingTerminal = false,
                                        streamStatus = DraftProgressStreamStatus.DISCONNECTED,
                                    )
                                    notice = "任务已到达终态，但核实详情失败；请点击「刷新原任务」核实清单后再预览。"
                                }
                            }
                        }
                        DraftProgressStreamOutcome.UNSUPPORTED -> {
                            draftProgress = DraftProgressState(
                                jobId = id,
                                phase = draftProgress?.phase,
                                streamStatus = DraftProgressStreamStatus.UNSUPPORTED,
                            )
                        }
                        DraftProgressStreamOutcome.DISCONNECTED -> {
                            draftProgress = DraftProgressState(
                                jobId = id,
                                phase = draftProgress?.phase,
                                streamStatus = DraftProgressStreamStatus.DISCONNECTED,
                            )
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: GeneratedAppsException) {
                    current()
                    if (e.code == "unauthorized" || (e.statusCode == 401 && e.code != "invalid_app_token")) {
                        applyUnauthorized(e)
                    } else {
                        draftProgress = DraftProgressState(
                            jobId = id,
                            phase = draftProgress?.phase,
                            streamStatus = DraftProgressStreamStatus.DISCONNECTED,
                        )
                    }
                }
            }
            progressWatchJob = watch
            progressWatchId = id
            try {
                watch.start()
                watch.join()
            } finally {
                if (progressWatchJob === watch) {
                    progressWatchJob = null
                    progressWatchId = null
                }
                if (!alive || (route as? GeneratedRoute.Job)?.id != id) {
                    if (draftProgress?.jobId == id) draftProgress = null
                }
            }
        }
    }

    private suspend fun jumpToJob(summary: GeneratedJobSummary) {
        stopDraftProgress()
        job = null
        replaceSummary(summary)
        route = GeneratedRoute.Job(summary.id)
        loadJob(summary.id)
    }

    private suspend fun loadJob(id: String) {
        val result = networkClient.job(token, id)
        current()
        updateJob(result)
    }

    private fun updateJob(value: GeneratedJob) {
        job = value
        replaceSummary(value.summary)
    }

    private fun replaceSummary(value: GeneratedJobSummary) {
        jobs = if (jobs.any { it.id == value.id }) jobs.map { if (it.id == value.id) value else it }
            else jobs + value
    }

    fun manage(app: GeneratedApp) {
        if (busy) return
        stopDraftProgress()
        leavePage()
        route = GeneratedRoute.Versions(app)
        notice = null
    }

    suspend fun preview(job: GeneratedJob) {
        if (offlineOnly) return
        operation {
            if (job.summary.status != "ready" || job.summary.kind != "draft" || job.manifest == null) {
                throw GeneratedAppsException("draft_not_ready")
            }
            stopDraftProgress()
            previewSeen = false
            renderingFailed = false
            runtime.openPreview(job.summary.id)
            current()
            route = GeneratedRoute.View(job.summary.appId, job.summary.name ?: "生成应用", previewJob = job.summary.id)
        }
    }

    fun acceptPreview(page: GeneratedOpenPage) {
        if (runtime.active(page) && (route as? GeneratedRoute.View)?.previewJob != null) previewSeen = true
    }

    suspend fun open(app: GeneratedApp, offline: Boolean = false) = operation { openApp(app, offline = offline || offlineOnly) }

    private suspend fun openApp(app: GeneratedApp, offline: Boolean = false, expected: Int? = null) {
        val effectiveOffline = offline || offlineOnly
        retryGate.lock()
        renderingFailed = false
        val journal = withContext(Dispatchers.IO) { cache.journal(identity, app.id) }
        current()
        if (offlineOnly && journal.timed == null) {
            throw GeneratedAppsException("snapshot_unavailable")
        }
        val lockedVersion = withContext(Dispatchers.IO) {
            if (journal.pending != null) {
                cache.selected(identity, app.id) ?: throw GeneratedAppsException("no_offline_bundle")
            } else null
        }
        current()
        if (lockedVersion != null && expected != null && lockedVersion != expected) {
            throw GeneratedAppsException("pending_blocks_version")
        }
        val opened = runtime.openPublished(app.id, version = lockedVersion ?: expected, online = !effectiveOffline)
        current()
        val actual = opened.bundle.manifest.version
        route = GeneratedRoute.View(app.id, app.name, cached = effectiveOffline)
        if (!offlineOnly && actual != app.currentVersion) notice = "目前使用已验证的资源 v$actual；并未替换为后台版本。"
        if (!offlineOnly) rememberOffline(app)
    }

    private suspend fun rememberOffline(app: GeneratedApp) {
        val entries = withContext(Dispatchers.IO) {
            if (cache.selected(identity,app.id) == null) return@withContext offlineEntries.load(identity)
            offlineEntries.save(identity, app)
        }
        current()
        cached = entries
    }

    suspend fun preparePublication(job: GeneratedJob): PublicationIntent.Publish? {
        if (offlineOnly) return null
        return operation {
            val view = route as? GeneratedRoute.View ?: return@operation null
            val id = job.summary.appId
            require(view.previewJob == job.summary.id && previewSeen && runtime.active(requireNotNull(page).page))
            checkVersionChange(id)
            val top = networkClient.catalog(token).singleOrNull { it.id == id }
            current()
            val base = top?.currentVersion ?: 0
            if (base != job.baseVersion || job.publishedVersion != null) {
                throw GeneratedAppsException("version_conflict")
            }
            PublicationIntent.Publish(id, job.summary.id, requireNotNull(job.manifest).hash, base, top?.revision ?: 0)
        }
    }

    suspend fun switchVersion(app: GeneratedApp, version: Int) {
        if (offlineOnly) return
        operation {
            checkVersionChange(app.id)
            val manifest = networkClient.manifest(token, app.id, version)
            val bytes = GENERATED_FILES.associateWith { networkClient.asset(token, manifest, it) }
            val bundle = GeneratedBundle(manifest, bytes)
            current()
            // Preflight a complete bundle before changing the remote active version or local selection.
            withContext(Dispatchers.IO) { cache.store(identity, bundle) }
            current()
            val request = PublicationIntent.Activate(app.id, uuid(), version, app.revision)
            publication.send(request)?.let { applyReceipt(it) }
        }
    }

    suspend fun publish(intent: PublicationIntent.Publish) {
        if (offlineOnly) return
        operation {
            checkVersionChange(intent.appId)
            val live = page
            if (!previewSeen || live == null || !runtime.active(live.page) ||
                (route as? GeneratedRoute.View)?.previewJob != intent.jobId ||
                live.page.bundle.manifest.hash != intent.hash) throw GeneratedAppsException("approval_not_current")
            publication.send(intent)?.let { applyReceipt(it) }
        }
    }

    suspend fun retryPublication() {
        if (offlineOnly) return
        operation {
            val pending = publication.pending ?: return@operation
            checkVersionChange(pending.appId)
            publication.retry()?.let { applyReceipt(it) }
        }
    }

    private suspend fun applyReceipt(receipt: GeneratedPublication) {
        val catalog = networkClient.catalog(token)
        current()
        apps = catalog
        val app = catalog.single { it.id == receipt.appId }
        // An old idempotent receipt must never replace a more recently activated version.
        if (app.currentVersion != receipt.version || app.revision != receipt.revision) {
            leavePage()
            route = GeneratedRoute.Versions(app)
            notice = "后台已继续更新，未激活较早的回执版本。"
            return
        }
        try {
            openApp(app, expected = receipt.version)
            notice = "已激活资源 v${receipt.version}，数据未回退。"
        } catch (e: GeneratedAppsException) {
            if (e.code == "unauthorized" || e.statusCode == 401) throw e
            current()
            route = GeneratedRoute.Versions(app)
            notice = "后台已确认版本，设备尚未下载验证。可重新打开；旧缓存没有替换。"
        }
    }

    suspend fun reviewProposal(job: GeneratedJob) {
        if (offlineOnly) return
        operation {
            val app = networkClient.catalog(token).singleOrNull { it.id == job.summary.appId }
                ?: throw GeneratedAppsException("generated_not_found")
            current()
            openApp(app)
            val current = requireNotNull(page)
            if (current.pending != null) throw GeneratedAppsException("retry_unavailable")
            if (runtime.reviewModelProposal(current.page, job.summary.id) == null) {
                notice = "建议已过期、当前不可写或修订不一致，请刷新后重新发起建议。"
            }
        }
    }

    suspend fun refreshData() {
        if (offlineOnly) return
        operation {
            val visible = route as? GeneratedRoute.View ?: return@operation
            if (visible.previewJob != null) return@operation
            val old = page ?: return@operation
            if (visible.cached) {
                val app = networkClient.catalog(token).singleOrNull { it.id == visible.appId }
                    ?: throw GeneratedAppsException("generated_not_found")
                current()
                // An explicit online refresh reopens the same verified resource, not the latest version.
                openApp(app, expected = old.page.bundle.manifest.version)
            }
            val fresh = requireNotNull(page)
            retryGate.lock()
            runtime.refresh(fresh.page)
            current()
            retryGate.unlock(fresh.page)
        }
    }

    fun requestTheme(
        scope: CoroutineScope, expected: GeneratedRoute.View, prior: GeneratedOpenPage,
        stillWanted: () -> Boolean,
    ) {
        fun matches() = alive && !busy && !renderingFailed && route === expected &&
            page?.page === prior && page?.pending == null && page?.approval == null &&
            publication.pending == null && runtime.active(prior) && stillWanted()

        themeRemount.request(scope, ::matches) {
            operation {
                remountForTheme(expected, prior)
            }
        }
    }

    private suspend fun remountForTheme(expected: GeneratedRoute.View, prior: GeneratedOpenPage) {
        if (expected.previewJob != null) {
            if (offlineOnly) return
            previewSeen = false
            runtime.openPreview(expected.previewJob)
        } else {
            val version = prior.bundle.manifest.version
            runtime.openPublished(expected.appId, version, online = !expected.cached && !offlineOnly)
        }
        current()
        retryGate.lock()
    }

    suspend fun confirm(page: GeneratedOpenPage, approval: GeneratedPortGate.Ticket) = operation {
        if (offlineOnly && !approval.offline) throw GeneratedAppsException("offline_recovery_only")
        retryGate.lock()
        runtime.confirm(page, approval)
        current()
        notice = if (approval.offline) "已保存到本机离线草稿（未同步到后台）。" else "数据已保存。"
    }
    fun dismiss(page: GeneratedOpenPage, approval: GeneratedPortGate.Ticket) { runtime.dismiss(page,approval) }

    suspend fun saveOfflineDraft(page: GeneratedOpenPage, document: JsonObject) = operation {
        runtime.saveOfflineDraft(page, document)
        current()
        notice = "已保存到本机离线草稿（未同步到后台）。"
    }

    suspend fun syncOfflineDraft(page: GeneratedOpenPage) {
        if (offlineOnly) return
        operation {
            retryGate.lock()
            runtime.syncOfflineDraft(page)
            current()
            notice = "本机草稿已同步到后台。"
        }
    }

    suspend fun resolveConflictKeepRemote(page: GeneratedOpenPage) {
        if (offlineOnly) return
        operation {
            retryGate.lock()
            runtime.resolveConflictKeepRemote(page)
            current()
            notice = "已保留服务端最新数据，本机草稿已丢弃。"
        }
    }

    suspend fun resolveConflictSubmit(page: GeneratedOpenPage, document: JsonObject) {
        if (offlineOnly) return
        operation {
            retryGate.lock()
            runtime.resolveConflictSubmit(page, document)
            current()
            notice = "冲突解决方案已保存到后台。"
        }
    }

    suspend fun retryData(page: GeneratedOpenPage) {
        if (offlineOnly) return
        operation {
            if (!retryGate.allows(page)) return@operation
            retryGate.lock()
            runtime.retry(page)
            current()
            notice = "已确认原数据变更。"
        }
    }

    suspend fun discard(page: GeneratedOpenPage) {
        if (offlineOnly) return
        operation {
            if (!retryGate.allows(page) || this.page?.pending?.conflict != true) return@operation
            val previous = runtime.discardPending(page)
            current()
            discardedDocument = previous?.document?.toString()
            retryGate.lock()
            notice = "已放弃原提交，草稿可供查看。请刷新后重新提交变更。"
        }
    }

    fun rendererFailed(expected: GeneratedRoute.View) {
        if (!alive || route != expected) return
        retryGate.lock()
        previewSeen = false
        renderingFailed = true
        notice = "页面已退出。请返回应用中心；不会自动重开。"
    }

    private fun leavePage() {
        repairReview = null
        themeRemount.cancel()
        runtime.close()
        retryGate.lock()
        previewSeen = false
        renderingFailed = false
        discardedDocument = null
    }

    private suspend fun checkVersionChange(appId: String) {
        val exists = withContext(Dispatchers.IO) { cache.journal(identity,appId).pending != null }
        current()
        if (exists) throw GeneratedAppsException("pending_blocks_version")
    }

    private suspend fun current() {
        currentCoroutineContext().ensureActive()
        if (!alive) throw CancellationException("Retired generated app identity")
    }

    private suspend fun <T> operation(block: suspend () -> T): T? {
        if (!alive || !hasToken || busy) return null
        busy = true
        notice = null
        loadOlderJobsError = null
        return try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            current()
            val api = e as? GeneratedAppsException
            if (api?.code == "unauthorized" || api?.statusCode == 401 && api.code != "invalid_app_token") {
                applyUnauthorized(api)
            }
            notice = if (api?.code == "pending_blocks_version") "此应用有未确认的数据变更。请先打开应用处理，再修改或切换版本。"
                else if (api?.code == "retry_unavailable") "请先在应用内刷新，再处理未确认的数据变更。"
                else generatedError(e)
            null
        } finally {
            busy = false
        }
    }

    private fun applyUnauthorized(error: GeneratedAppsException) {
        stopDraftProgress()
        pendingFormReplace = null
        leavePage()
        route = GeneratedRoute.Center
        denial = true
        apps = emptyList()
        cached = emptyList()
        jobs = emptyList()
        jobsNextBefore = null
        visitedJobCursors.clear()
        loadingOlderJobs = false
        loadOlderJobsError = null
        job = null
        notice = generatedError(error)
        onUnauthorized(token)
    }

    private fun uuid() = UUID.randomUUID().toString()
}

private val TERMINAL_JOB_STATUSES = setOf("ready", "failed", "cancelled", "interrupted")

private fun validText(value: String, limit: Int) =
    value.isNotBlank() && codePointLength(value) in 1..limit && !hasLoneSurrogate(value)
