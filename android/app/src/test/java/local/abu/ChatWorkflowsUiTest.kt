package local.abu

import kotlinx.coroutines.test.runTest
import local.abu.data.ChatHistory
import local.abu.data.*
import local.abu.ui.ChatSession
import local.abu.ui.model.*
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.time.Instant
import kotlin.test.*

class ChatWorkflowsUiTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun reminderIntentDetectsClearSchedulesWithoutHijackingOrdinaryChat() {
        assertTrue(detectReminderIntent("每周五晚上八点提醒我倒垃圾"))
        assertTrue(detectReminderIntent("明天上午9点提醒我开会"))
        assertTrue(detectReminderIntent("10分钟后提醒我关火"))
        assertTrue(detectReminderIntent("帮我设个提醒，周三下午三点体检"))
        assertTrue(detectReminderIntent("提醒我买牛奶"))

        // Ordinary chat containing "提醒" must NOT be hijacked.
        assertFalse(detectReminderIntent("提醒我一下你刚才说了什么"))
        assertFalse(detectReminderIntent("这个提醒功能怎么用？"))
        assertFalse(detectReminderIntent("提醒卡片的样式好看吗？"))
        assertFalse(detectReminderIntent("谢谢你的提醒"))
        assertFalse(detectReminderIntent("刚才的提醒我看到了"))
        assertFalse(detectReminderIntent("请写一段提醒大家注意安全的通知"))
        assertFalse(detectReminderIntent("记住：提醒自己每天喝水"))
        assertFalse(detectReminderIntent("   "))
    }

    @Test
    fun reminderSendDoesNotStartModelReplyAndPreservesFlagsAcrossPendingRetry() = runTest {
        val store = PendingSendStore(temp.root, "https://one", "alice", "tok")
        val state = ChatSession("tok", pendingStore = store).forSession("abu", "s1")
        state.refreshHistory { ChatHistory(state.messages, modelConfigured = true, sessionId = state.sessionId) }
        state.draft = "每周五晚上八点提醒我倒垃圾"
        assertTrue(state.isReminderSend)

        var replyStarted = 0
        var firstTicket: PendingSend? = null
        assertFailsWith<IOException> {
            state.submit(false, { ticket ->
                firstTicket = ticket
                assertTrue(ticket.reminder)
                assertEquals("", ticket.quoteId)
                throw IOException("lost receipt")
            }, { replyStarted++ })
        }
        assertEquals(0, replyStarted)

        // Reopen restores exact reminder=true pending ticket.
        val reopened = ChatSession("tok", pendingStore = store).forSession("abu", "s1")
        reopened.refreshHistory { ChatHistory(reopened.messages, modelConfigured = true, sessionId = reopened.sessionId) }
        assertEquals(firstTicket, reopened.pending)
        assertTrue(reopened.pending?.reminder == true)

        // Retry saves reminder message without invoking model.
        reopened.submit(true, { ticket ->
            assertTrue(ticket.reminder)
            ChatMessage(
                id = ticket.id,
                content = ticket.text,
                createdAt = "2026-12-03T10:00:00Z",
                botId = "abu",
                sessionId = "s1",
                reminderPlanId = "plan-stable-1",
            )
        }, { replyStarted++ })
        assertEquals(0, replyStarted)
        assertNull(reopened.pending)
        assertEquals("plan-stable-1", reopened.messages.single().reminderPlanId)

        // User can explicitly switch back to normal chat even when reminder phrasing is detected.
        reopened.draft = "每周五晚上八点提醒我倒垃圾"
        assertTrue(reopened.isReminderSend)
        reopened.setReminderMode(false)
        assertFalse(reopened.isReminderSend)
        reopened.submit(false, { ticket ->
            assertFalse(ticket.reminder)
            ChatMessage(ticket.id, ticket.text, "2026-12-03T10:01:00Z", botId = "abu", sessionId = "s1")
        }, { replyStarted++ })
        assertEquals(1, replyStarted)
    }

    @Test
    fun confirmedChatCardUsesStoredPlanKindForItsTitle() {
        val input = TaskPlanInput(
            "plan1", "abu", "整理资讯", "ai_task", "once", "UTC",
            runAt = "2026-12-06T12:00:00Z", sessionId = "research",
        )
        val plan = TaskPlan(input, "active", input.runAt, null, null, null)
        assertEquals("AI 定时任务", ReminderCardPhase.Confirmed(plan).title)
        assertEquals(
            "定时提醒",
            ReminderCardPhase.Confirmed(plan.copy(input = input.copy(kind = "reminder"))).title,
        )
    }

    @Test
    fun reminderCoordinatorHandlesDraftAmbiguityStableIdUncertainReceiptConflictAndDelete() = runTest {
        val now = Instant.parse("2026-12-03T10:00:00Z")
        var storedPlan: TaskPlan? = null
        var deleted = false
        var createCalls = 0
        var failNextCreate: TaskException? = null
        var draftResponse = ReminderDraft("倒垃圾", "weekly", runAt = null, weekday = null, localTime = "20:00")

        val coordinator = ChatReminderCoordinator(
            familyAccountEnabled = { true },
            getPlan = { _, _, _ ->
                if (deleted) throw TaskException("plan_deleted", 410)
                storedPlan
            },
            fetchDraft = { _, _, _, _, _ -> draftResponse },
            createPlan = { _, input ->
                createCalls++
                failNextCreate?.let { fail ->
                    failNextCreate = null
                    throw fail
                }
                val created = TaskPlan(input, "active", "2026-12-04T12:00:00Z", null, null, null)
                storedPlan = created
                created
            },
            deletePlan = { _, _, _ ->
                storedPlan = null
                deleted = true
            },
            clock = { now },
            defaultTimeZone = { "Asia/Shanghai" },
        )

        // Ambiguous draft (missing weekday) opens editing and refuses confirmation without guessing.
        coordinator.loadIfNeeded("tok", "abu", "default", "m1", "plan-fixed-1")
        val initial = coordinator.entryOf("plan-fixed-1")
        val draftPhase = assertIs<ReminderCardPhase.DraftReady>(initial.phase)
        assertTrue(draftPhase.form.editing)
        assertTrue(draftPhase.form.missingOrInvalidReasons(now).isNotEmpty())
        assertNull(coordinator.confirmCreate("tok", "abu", "plan-fixed-1"))
        assertEquals(0, createCalls)

        // Complete weekday -> uncertain network receipt -> reconcile via refresh without duplicating.
        coordinator.updateForm("plan-fixed-1") { it.copy(weekday = 5) }
        failNextCreate = TaskException("connection_failed")
        assertNull(coordinator.confirmCreate("tok", "abu", "plan-fixed-1"))
        assertTrue(coordinator.entryOf("plan-fixed-1").uncertainCreateReceipt)
        assertEquals(1, createCalls)

        // Simulate server actually created the plan before response dropped; id_conflict reconciles cleanly.
        val expectedInput = TaskPlanInput(
            id = "plan-fixed-1",
            botId = "abu",
            content = "倒垃圾",
            kind = "reminder",
            frequency = "weekly",
            timeZone = "Asia/Shanghai",
            runAt = null,
            weekday = 5,
            localTime = "20:00",
        )
        storedPlan = TaskPlan(expectedInput, "active", "2026-12-04T12:00:00Z", null, null, null)
        failNextCreate = TaskException("id_conflict", 409)
        val reconciled = coordinator.confirmCreate("tok", "abu", "plan-fixed-1")
        assertEquals("plan-fixed-1", reconciled?.input?.id)
        assertIs<ReminderCardPhase.Confirmed>(coordinator.entryOf("plan-fixed-1").phase)

        // Cancel deletes plan and transitions to Deleted.
        assertTrue(coordinator.cancelPlan("tok", "abu", "plan-fixed-1"))
        assertIs<ReminderCardPhase.Deleted>(coordinator.entryOf("plan-fixed-1").phase)

        // Reopen with plan_deleted from server stays Deleted.
        coordinator.invalidate()
        coordinator.loadIfNeeded("tok", "abu", "default", "m1", "plan-fixed-1")
        assertIs<ReminderCardPhase.Deleted>(coordinator.entryOf("plan-fixed-1").phase)
    }

    @Test
    fun reminderCoordinatorShowsExplicitNoticeForDevToken() = runTest {
        var networkCalls = 0
        val coordinator = ChatReminderCoordinator(
            familyAccountEnabled = { false },
            getPlan = { _, _, _ -> networkCalls++; null },
            fetchDraft = { _, _, _, _, _ -> networkCalls++; error("should not fetch") },
            createPlan = { _, _ -> networkCalls++; error("should not create") },
            deletePlan = { _, _, _ -> networkCalls++ },
        )
        coordinator.loadIfNeeded("dev-tok", "abu", "default", "m1", "plan-1")
        assertEquals(0, networkCalls)
        val phase = assertIs<ReminderCardPhase.FamilyAccountRequired>(coordinator.entryOf("plan-1").phase)
        assertTrue(phase.message.contains("家庭账号"))
    }

    @Test
    fun textMaterialValidationEnforcesCodePointsUtf8AndNameBounds() {
        val exact = "🌿".repeat(MAX_TEXT_MATERIAL_CODE_POINTS)
        val ok = assertIs<MaterialPrepareResult.Ready<PreparedTextMaterial>>(
            validateTextMaterial("  会议纪要\t.txt  ", "\uFEFF$exact"),
        )
        assertEquals(MAX_TEXT_MATERIAL_CODE_POINTS, ok.value.codePoints)
        assertEquals("会议纪要 .txt", ok.value.name)

        assertIs<MaterialPrepareResult.Error>(validateTextMaterial("big.txt", exact + "a"))
        assertIs<MaterialPrepareResult.Error>(validateTextMaterial("empty.txt", "   \n\t "))
        assertIs<MaterialPrepareResult.Error>(validateTextBytes("bad.txt", byteArrayOf(0xFF.toByte(), 0xFE.toByte())))

        val longPdfName = "超长合同名称".repeat(30) + ".pdf"
        val pageName = formatPdfPageMaterialName(longPdfName, pageIndexZeroBased = 2, totalPages = 8)
        assertTrue(pageName.contains("第3/8页"))
        assertTrue(pageName.codePointCount(0, pageName.length) <= MAX_MATERIAL_NAME_CODE_POINTS)
    }

    @Test
    fun imageLimitsScalingBoundedCopyAndPdfTempCleanupWork() {
        assertNull(validateImageSpec(2000, 2000, MAX_IMAGE_MATERIAL_BYTES, "image/png"))
        assertNull(validateImageSpec(4096, 976, 1024, "image/jpeg"))
        assertNotNull(validateImageSpec(4097, 100, 1024, "image/jpeg"))
        assertNotNull(validateImageSpec(2001, 2001, 1024, "image/jpeg"))
        assertNotNull(validateImageSpec(100, 100, MAX_IMAGE_MATERIAL_BYTES + 1, "image/png"))
        assertNotNull(validateImageSpec(100, 100, 1024, "image/gif"))

        val (scaledW, scaledH) = computeTargetImageSize(6000, 4000)
        assertTrue(scaledW <= MAX_IMAGE_MATERIAL_DIMENSION)
        assertTrue(scaledH <= MAX_IMAGE_MATERIAL_DIMENSION)
        assertTrue(scaledW.toLong() * scaledH.toLong() <= MAX_IMAGE_MATERIAL_PIXELS)

        assertNull(readBoundedBytes(ByteArrayInputStream(ByteArray(11)), 10))
        assertEquals(10, readBoundedBytes(ByteArrayInputStream(ByteArray(10)), 10)?.size)

        val dst = File(temp.root, "overflow.pdf")
        assertNull(copyBoundedToFile(ByteArrayInputStream(ByteArray(1025)), dst, 1024))
        assertFalse(dst.exists())

        val stagedFile = File(temp.root, "staged.pdf").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val pdf = StagedMaterial.Pdf(
            name = "report.pdf",
            tempFile = stagedFile,
            fileBytes = 3L,
            pageCount = 2,
            selectedPageIndex = 1,
            renderedPage = RenderedPdfPage(1, "image/jpeg", 800, 1000, 100, "AAAA", byteArrayOf(1)),
        )
        val wire = pdf.toChatMaterial("vision-1", "dest-vision-1")
        assertEquals("image/jpeg", wire.mime)
        assertTrue(wire.name.contains("第2/2页"))
        assertEquals("vision-1", wire.modelId)
        assertEquals("dest-vision-1", wire.destinationId)
        assertFailsWith<IllegalArgumentException> { pdf.toChatMaterial("vision-1", "") }
        pdf.cleanup()
        assertFalse(stagedFile.exists())
    }

    @Test
    fun quotingAndCollapsibleSummaryFollowSessionIsolationAndInvalidationRules() = runTest {
        val store = PendingSendStore(temp.root, "https://one", "alice", "tok")
        val session = ChatSession("tok", pendingStore = store)
        val state = session.forSession("abu", "s1")
        val oldMsg = ChatMessage("m-old", "早期决定：周末去爬山", "2026-12-01T08:00:00Z", botId = "abu", sessionId = "s1")
        val otherSessionMsg = ChatMessage("m-other", "别的会话", "2026-12-01T08:00:00Z", botId = "abu", sessionId = "s2")
        state.update(oldMsg)

        // Cross-session quote rejected locally.
        assertFailsWith<IllegalArgumentException> { state.setQuote(otherSessionMsg) }

        // Quote can be set and revoked before sending.
        state.setQuote(oldMsg)
        assertEquals("m-old", state.quotedMessage?.id)
        state.clearQuote()
        assertNull(state.quotedMessage)

        // source_not_found clears pending + quote while preserving user draft.
        state.setQuote(oldMsg)
        state.draft = "继续聊聊这个决定"
        state.submit(false, { ticket ->
            assertEquals("m-old", ticket.quoteId)
            throw ChatException("source gone", "source_not_found", 404)
        }, { fail("no reply on source_not_found") })
        assertNull(state.pending)
        assertNull(state.quotedMessage)
        assertEquals("继续聊聊这个决定", state.draft)
        assertTrue(state.error?.contains("引用") == true)

        // Summary starts collapsed, loads on demand, and invalidates when messages change or delete.
        assertFalse(state.summaryExpanded)
        state.loadSummary { "早期决定周末去爬山。" }
        assertTrue(state.summaryLoaded)
        assertEquals("早期决定周末去爬山。", state.summaryText)

        state.setQuote(oldMsg)
        state.removeMessage("m-old")
        assertNull(state.quotedMessage)
        assertFalse(state.summaryLoaded)
        assertNull(state.summaryText)
    }

    @Test
    fun materialHandoffRequiresPairedFieldsPersistsTargetModelAndDestinationAndHandlesModelChanged() = runTest {
        val store = PendingCollaborationStore(temp.root, "https://one", "alice", "tok")
        fun newState() = ChatCollaborationState(
            botId = "abu",
            sessionId = "s1",
            readPending = { store.read("abu", "s1") },
            writePending = { old, next -> store.replace("abu", "s1", old, next) },
            newId = { "run-1" },
        )
        val leafBot = Bot("leaf", "小叶", "", BotAvatar.LEAF, 1, modelId = "gpt-vision")
        val initialModels = listOf(RoleModel("gpt-vision", "视觉模型", vision = true, destinationId = "dest-v1"))
        val state = newState()
        state.refresh { CollaborationState("abu", "s1", enabled = true, revision = 1, runs = emptyList()) }
        state.taskDraft = "请帮我审阅这份截图"

        // Source without target is blocked.
        state.selectMaterialHandoff(sourceMessageId = "m-img", targetBotId = null, frozenTarget = null)
        assertFalse(state.canSubmitNewTask)

        // Target without frozen destinationId is also blocked.
        state.selectTargetBot("leaf", frozenTarget = null)
        assertFalse(state.canSubmitNewTask)

        // Pairing target bot + source message + frozen destination enables handoff and persists both modelId & destinationId.
        val frozen = assertNotNull(freezeRouteTarget("leaf", listOf(leafBot), initialModels))
        state.selectTargetBot("leaf", frozenTarget = frozen)
        assertTrue(state.canSubmitNewTask)
        assertFalse(
            state.startTask(
                liveBots = listOf(leafBot),
                liveModels = initialModels,
                post = { ticket ->
                    assertEquals("leaf", ticket.targetBotId)
                    assertEquals("m-img", ticket.sourceMessageId)
                    assertEquals("gpt-vision", ticket.targetModelId)
                    assertEquals("dest-v1", ticket.targetDestinationId)
                    throw IOException("timeout")
                },
                load = { fail("no reload") },
            ),
        )
        val reopened = newState()
        assertEquals("leaf", reopened.pendingStart?.targetBotId)
        assertEquals("m-img", reopened.pendingStart?.sourceMessageId)
        assertEquals("gpt-vision", reopened.pendingStart?.targetModelId)
        assertEquals("dest-v1", reopened.pendingStart?.targetDestinationId)

        // Retry replays the exact persisted targetDestinationId ("dest-v1"), never overwriting with a newer catalog ("dest-v2").
        val driftedModels = listOf(RoleModel("gpt-vision", "视觉模型", vision = true, destinationId = "dest-v2"))
        reopened.refresh { CollaborationState("abu", "s1", enabled = true, revision = 1, runs = emptyList()) }
        assertFalse(
            reopened.startTask(
                retryOriginal = true,
                liveBots = listOf(leafBot),
                liveModels = driftedModels,
                post = { ticket ->
                    assertEquals("dest-v1", ticket.targetDestinationId)
                    throw ChatException("changed", "material_model_changed", 409)
                },
                load = { fail("no reload") },
            ),
        )
        assertNull(reopened.pendingStart)
        assertNull(reopened.frozenHandoffTarget)
        assertTrue(reopened.modelChangedRequiresRefresh)
        assertTrue(reopened.error?.contains("重新预览") == true)

        assertTrue(collabReminderPlanId("run-123").matches(Regex("[A-Za-z0-9_-]{1,128}")))
    }

    @Test
    fun materialRouteUsesSessionModelSnapshotNotRoleModel() {
        val role = Bot("abu", "阿布", "", local.abu.data.BotAvatar.ABU, 1, "role-model")
        val bots = listOf(role)
        val models = listOf(
            RoleModel("", "服务默认模型", vision = false, destinationId = "server-route"),
            RoleModel("role-model", "角色模型", vision = false, destinationId = "role-route"),
            RoleModel("fast", "快速模型", vision = false, destinationId = "fast-route"),
        )
        val frozen = assertNotNull(freezeRouteTarget("abu", bots, models, "fast"))
        assertEquals("fast", frozen.modelId)
        assertEquals("fast-route", frozen.destinationId)
        assertEquals(
            RouteBlockReason.NONE,
            evaluateRouteGate(frozen, bots, models, requiresVision = false, currentModelId = "fast"),
        )
        assertEquals(
            RouteBlockReason.ROUTE_CHANGED,
            evaluateRouteGate(frozen, bots, models, requiresVision = false, currentModelId = "role-model"),
        )
        // A removed explicit selection cannot be frozen, and the server default snapshot uses "".
        assertNull(freezeRouteTarget("abu", bots, models, "removed"))
        val defaultFrozen = assertNotNull(freezeRouteTarget("abu", bots, models, ""))
        assertEquals("server-route", defaultFrozen.destinationId)
    }

    @Test
    fun materialRouteGuardFreezesDefaultAndNamedDestinationAndBlocksSameIdNameRouteDrift() {
        val defaultBot = Bot("abu", "阿布", "", BotAvatar.ABU, 1, modelId = "")
        val peerBot = Bot("peer", "小叶", "", BotAvatar.LEAF, 1, modelId = "reader")
        val bots = listOf(defaultBot, peerBot)

        // Missing destinationId or empty catalog must block sending.
        assertNull(freezeRouteTarget("abu", bots, emptyList()))
        assertNull(freezeRouteTarget("abu", bots, listOf(RoleModel("", "默认模型", vision = true, destinationId = ""))))
        assertEquals(
            RouteBlockReason.MISSING_DESTINATION,
            evaluateRouteGate(null, bots, emptyList(), requiresVision = false),
        )

        // Freeze both default (modelId="") and named ("reader") destination fingerprints.
        val modelsV1 = listOf(
            RoleModel("", "默认模型", vision = true, destinationId = "route-default-1"),
            RoleModel("reader", "阅读模型", vision = false, destinationId = "route-reader-1"),
        )
        val frozenDefault = assertNotNull(freezeRouteTarget("abu", bots, modelsV1))
        val frozenPeer = assertNotNull(freezeRouteTarget("peer", bots, modelsV1))
        assertEquals("", frozenDefault.modelId)
        assertEquals("route-default-1", frozenDefault.destinationId)
        assertEquals("route-reader-1", frozenPeer.destinationId)
        assertEquals(RouteBlockReason.NONE, evaluateRouteGate(frozenDefault, bots, modelsV1, requiresVision = true))
        assertEquals(RouteBlockReason.NONE, evaluateRouteGate(frozenPeer, bots, modelsV1, requiresVision = false))
        assertEquals(RouteBlockReason.VISION_UNSUPPORTED, evaluateRouteGate(frozenPeer, bots, modelsV1, requiresVision = true))

        // Same model ID AND same display name, but destinationId changed -> MUST block as ROUTE_CHANGED.
        val modelsDrifted = listOf(
            RoleModel("", "默认模型", vision = true, destinationId = "route-default-2"),
            RoleModel("reader", "阅读模型", vision = false, destinationId = "route-reader-2"),
        )
        assertEquals(RouteBlockReason.ROUTE_CHANGED, evaluateRouteGate(frozenDefault, bots, modelsDrifted, requiresVision = false))
        assertEquals(RouteBlockReason.ROUTE_CHANGED, evaluateRouteGate(frozenPeer, bots, modelsDrifted, requiresVision = false))

        // Explicitly re-freezing after reloading catalog allows sending against the new previewed route.
        val refrozenPeer = assertNotNull(freezeRouteTarget("peer", bots, modelsDrifted))
        assertEquals("route-reader-2", refrozenPeer.destinationId)
        assertEquals(RouteBlockReason.NONE, evaluateRouteGate(refrozenPeer, bots, modelsDrifted, requiresVision = false))

        // Server-reported material_model_changed blocks until explicitly cleared & re-previewed.
        assertEquals(
            RouteBlockReason.SERVER_MODEL_CHANGED,
            evaluateRouteGate(refrozenPeer, bots, modelsDrifted, requiresVision = false, serverModelChanged = true),
        )
    }

    @Test
    fun handoffBlocksSameIdNameRouteDriftBeforeDispatchAndIsolatesAccounts() = runTest {
        val aliceStore = PendingCollaborationStore(temp.root, "https://one", "alice", "tok-a")
        val bobStore = PendingCollaborationStore(temp.root, "https://one", "bob", "tok-b")
        val alice = ChatCollaborationState(
            botId = "abu",
            sessionId = "default",
            readPending = { aliceStore.read("abu", "default") },
            writePending = { old, next -> aliceStore.replace("abu", "default", old, next) },
            newId = { "run-route" },
        )
        val peer = Bot("peer", "小叶", "", BotAvatar.LEAF, 1, modelId = "reader")
        val modelsV1 = listOf(RoleModel("reader", "阅读模型", vision = false, destinationId = "dest-old"))
        val modelsV2 = listOf(RoleModel("reader", "阅读模型", vision = false, destinationId = "dest-new"))

        alice.refresh { CollaborationState("abu", "default", enabled = true, revision = 1, runs = emptyList()) }
        alice.taskDraft = "请总结这份材料"
        alice.selectMaterialHandoff("msg-1", "peer", freezeRouteTarget("peer", listOf(peer), modelsV1))

        // Route changed under the same modelId & display name -> blocked BEFORE any POST!
        assertEquals(RouteBlockReason.ROUTE_CHANGED, alice.handoffRouteBlockReason(listOf(peer), modelsV2))
        var postCount = 0
        assertFalse(
            alice.startTask(
                liveBots = listOf(peer),
                liveModels = modelsV2,
                post = { postCount++; error("must not post after route drift") },
                load = { fail("no reload") },
            ),
        )
        assertEquals(0, postCount)
        assertNull(alice.pendingStart)

        // Explicit refreeze after catalog reload unlocks dispatch with the new confirmed destinationId.
        alice.refreezeHandoffTarget(listOf(peer), modelsV2)
        assertEquals(RouteBlockReason.NONE, alice.handoffRouteBlockReason(listOf(peer), modelsV2))
        assertFalse(
            alice.startTask(
                liveBots = listOf(peer),
                liveModels = modelsV2,
                post = { ticket ->
                    postCount++
                    assertEquals("dest-new", ticket.targetDestinationId)
                    throw IOException("network drop")
                },
                load = { fail("no reload") },
            ),
        )
        assertEquals(1, postCount)
        assertEquals("dest-new", aliceStore.read("abu", "default")?.targetDestinationId)
        // Switching account never sees Alice's pending handoff slot.
        assertNull(bobStore.read("abu", "default"))
    }

    @Test
    fun botsStateLoadsModelsPreservesModelIdAndFlagsUnavailableModels() = runTest {
        val catalog = listOf(
            RoleModel("", "默认模型", vision = false, destinationId = "dest-default"),
            RoleModel("vision-pro", "视觉助手模型", vision = true, destinationId = "dest-vision"),
        )
        var remote = Bot("abu", "阿布", "", BotAvatar.ABU, 1, modelId = "removed-model")
        val state = BotsState(
            load = { listOf(remote) },
            create = { _, bot -> bot },
            update = { _, bot ->
                if (bot.modelId == "bad") throw BotsException("model_unavailable", 400)
                bot.copy(revision = bot.revision + 1).also { remote = it }
            },
            loadModels = { catalog },
        )
        state.setToken("tok")
        state.refresh()

        assertTrue(state.modelsLoaded)
        assertEquals(2, state.models.size)
        // Bot's missing model is flagged explicitly, never silently wiped.
        assertTrue(state.isModelUnavailable("removed-model"))
        assertFalse(state.isModelUnavailable("vision-pro"))
        assertEquals(true, state.modelFor("vision-pro")?.vision)

        state.startEdit("abu")
        assertEquals("removed-model", state.fields.modelId)
        state.editFields(state.fields.copy(modelId = "bad"))
        state.save()
        assertTrue(state.error?.contains("模型") == true)

        state.editFields(state.fields.copy(modelId = "vision-pro"))
        state.save()
        assertEquals("vision-pro", remote.modelId)
        assertEquals(2L, remote.revision)

        assertTrue(workflowChatErrorMessage(ChatException("", "vision_not_supported"), "").contains("不支持图片"))
        assertTrue(workflowChatErrorMessage(ChatException("", "material_model_changed"), "").contains("变更"))
    }

    @Test
    fun confirmButtonsStayShortAndNeverEmbedDynamicBotNames() {
        assertEquals("确认发送", local.abu.ui.components.materialConfirmButtonLabel(sending = false, retrying = false))
        assertEquals("重试发送", local.abu.ui.components.materialConfirmButtonLabel(sending = false, retrying = true))
        assertEquals("发送中…", local.abu.ui.components.materialConfirmButtonLabel(sending = true, retrying = false))
        assertEquals("确认交接", local.abu.ui.components.handoffConfirmButtonLabel(isMaterialHandoff = true))
        assertEquals("派发协作", local.abu.ui.components.handoffConfirmButtonLabel(isMaterialHandoff = false))
    }
}
