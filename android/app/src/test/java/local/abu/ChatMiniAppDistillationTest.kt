package local.abu

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import local.abu.data.*
import local.abu.miniapps.todoIdentity
import local.abu.platform.createHealthHttpClient
import local.abu.ui.model.*
import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.*

class ChatMiniAppDistillationTest {
    private val tokenA = "a".repeat(32)
    private val tokenB = "b".repeat(32)

    @Test
    fun extractsOnlyConfirmedQaFromCurrentAccountRoleAndSession() {
        val messages = listOf(
            // Confirmed Q&A in current bot + session -> included with both question & answer.
            ChatMessage(
                id = "m1",
                content = "  我想做一个阅读记录工具，记录书名、日期和页数  ",
                createdAt = "2026-11-30T08:00:00Z",
                reply = "  好的，可以设计列表和今日页数合计。  ",
                replyStatus = "completed",
                botId = "abu",
                sessionId = "s-reading",
            ),
            // Different session of same bot -> MUST be excluded.
            ChatMessage(
                id = "m-other-session",
                content = "另一段会话里的私密内容",
                createdAt = "2026-11-30T08:01:00Z",
                reply = "另一段会话的回复",
                replyStatus = "completed",
                botId = "abu",
                sessionId = DEFAULT_SESSION_ID,
            ),
            // Different bot with same session id -> MUST be excluded.
            ChatMessage(
                id = "m-other-bot",
                content = "其他角色的讨论",
                createdAt = "2026-11-30T08:02:00Z",
                reply = "其他角色的回复",
                replyStatus = "completed",
                botId = "leaf",
                sessionId = "s-reading",
            ),
            // Interrupted partial reply -> user question is saved, interrupted partial reply MUST be excluded.
            ChatMessage(
                id = "m2",
                content = "再加一个按书名筛选",
                createdAt = "2026-11-30T08:03:00Z",
                reply = "半截被中断的临时文本不应该带入",
                replyStatus = "interrupted",
                botId = "abu",
                sessionId = "s-reading",
            ),
            // Failed reply -> user question is saved, failed reply MUST be excluded.
            ChatMessage(
                id = "m3",
                content = "支持导出 JSON 视图",
                createdAt = "2026-11-30T08:04:00Z",
                reply = "失败残留",
                replyStatus = "failed",
                botId = "abu",
                sessionId = "s-reading",
            ),
            // Running reply on server -> MUST be excluded entirely.
            ChatMessage(
                id = "m-running",
                content = "还在跑的消息",
                createdAt = "2026-11-30T08:05:00Z",
                reply = "运行中草稿",
                replyStatus = "running",
                botId = "abu",
                sessionId = "s-reading",
            ),
            // Currently streaming message in UI -> MUST be excluded entirely.
            ChatMessage(
                id = "m-streaming",
                content = "正在流式生成的消息",
                createdAt = "2026-11-30T08:06:00Z",
                reply = "流式临时文本",
                replyStatus = "",
                botId = "abu",
                sessionId = "s-reading",
            ),
        )

        val context = extractChatDistillationContext(
            token = tokenA,
            botId = "abu",
            botName = "阿布",
            sessionId = "s-reading",
            sessionTitle = "阅读记录讨论",
            messages = messages,
            activeStreamingMessageId = "m-streaming",
        )

        assertEquals(todoIdentity(tokenA), context.identity)
        assertEquals("abu", context.botId)
        assertEquals("s-reading", context.sessionId)
        assertEquals(listOf("m1", "m2", "m3"), context.turns.map { it.messageId })
        assertEquals("我想做一个阅读记录工具，记录书名、日期和页数", context.turns[0].question)
        assertEquals("好的，可以设计列表和今日页数合计。", context.turns[0].answer)
        assertEquals("再加一个按书名筛选", context.turns[1].question)
        assertNull(context.turns[1].answer)
        assertEquals("支持导出 JSON 视图", context.turns[2].question)
        assertNull(context.turns[2].answer)

        val composed = composeDistilledRequest(context, context.turns.map { it.messageId }.toSet(), GenerationAction.NEW, null)
        assertFalse(composed.contains("另一段会话"))
        assertFalse(composed.contains("其他角色"))
        assertFalse(composed.contains("半截被中断"))
        assertFalse(composed.contains("失败残留"))
        assertFalse(composed.contains("还在跑"))
        assertFalse(composed.contains("流式临时文本"))
        assertFalse(composed.contains(tokenA))
        assertTrue(composed.contains("阅读记录工具"))
        assertTrue(composed.contains("今日页数合计"))

        // Blank token produces an empty context.
        val anonymous = extractChatDistillationContext("", "abu", "阿布", "s-reading", "阅读记录讨论", messages)
        assertTrue(anonymous.turns.isEmpty())
    }

    @Test
    fun truncationRespectsCodePointBoundaryAndNeverSplitsSurrogatePairs() {
        // 📚 is U+1F4DA (2 UTF-16 chars, 1 code point); 𠀀 is U+20000 (2 UTF-16 chars, 1 code point).
        val boundaryText = "a".repeat(3998) + "📚𠀀🎉"
        assertEquals(4001, codePointLength(boundaryText))
        assertEquals(4004, boundaryText.length)

        val trimmed = trimRequestToLimit(boundaryText)
        assertTrue(trimmed.wasTrimmed)
        assertEquals(4001, trimmed.originalCodePoints)
        assertEquals(GENERATED_REQUEST_MAX_CODE_POINTS, trimmed.resultCodePoints)
        assertEquals(GENERATED_REQUEST_MAX_CODE_POINTS, codePointLength(trimmed.text))
        assertFalse(hasLoneSurrogate(trimmed.text), "Trimmed output must never end with a half code point")
        assertTrue(trimmed.text.endsWith("📚…"))

        // All-emoji payload well above 4000 code points.
        val emojis = "📚".repeat(4200)
        assertEquals(4200, codePointLength(emojis))
        val emojiTrim = trimRequestToLimit(emojis)
        assertTrue(emojiTrim.wasTrimmed)
        assertEquals(4000, codePointLength(emojiTrim.text))
        assertFalse(hasLoneSurrogate(emojiTrim.text))

        // Within limit stays untouched.
        val exact = "a".repeat(3999) + "📚"
        assertEquals(4000, codePointLength(exact))
        val unchanged = trimRequestToLimit(exact)
        assertFalse(unchanged.wasTrimmed)
        assertEquals(exact, unchanged.text)

        // Direct truncateToCodePoints with no ellipsis right on a surrogate pair boundary.
        val direct = truncateToCodePoints("a".repeat(3999) + "𠀀", 4000)
        assertEquals(4000, codePointLength(direct))
        assertFalse(hasLoneSurrogate(direct))
        val directShorter = truncateToCodePoints("a".repeat(3998) + "𠀀b", 3999)
        assertEquals(3999, codePointLength(directShorter))
        assertFalse(hasLoneSurrogate(directShorter))
        assertTrue(directShorter.endsWith("𠀀"))
    }

    @Test
    fun crossAccountAndCrossBotChatContextIsRejectedAndPreviewEditRemoveWorks() {
        val root = Files.createTempDirectory("chat-distill-isolation").toFile()
        val http = createHealthHttpClient()
        try {
            val client = GeneratedAppsClient(http) { "http://127.0.0.1:1" }
            val state = GeneratedUiState(client, tokenA, root, GeneratedOfflineEntries(root.resolve("dir")))
            val foreignAccountContext = extractChatDistillationContext(
                token = tokenB,
                botId = "abu",
                botName = "阿布",
                sessionId = "s1",
                sessionTitle = "账号B私密讨论",
                messages = listOf(ChatMessage("m1", "账号B的秘密需求", "", "账号B的回复", "completed", "abu", "s1")),
            )
            // Account B context must NEVER leak into Account A's form.
            state.start(GenerationAction.NEW, "abu", chatContext = foreignAccountContext)
            val formAfterForeignAccount = assertIs<GeneratedRoute.Form>(state.route).form
            assertNull(formAfterForeignAccount.chatContext)
            assertEquals("", formAfterForeignAccount.request)

            // Bot B context must NEVER leak into Bot A's form.
            val otherBotContext = extractChatDistillationContext(
                token = tokenA,
                botId = "leaf",
                botName = "小叶",
                sessionId = "s1",
                sessionTitle = "小叶讨论",
                messages = listOf(ChatMessage("m1", "小叶的讨论", "", "小叶回复", "completed", "leaf", "s1")),
            )
            state.start(GenerationAction.NEW, "abu", chatContext = otherBotContext)
            val formAfterOtherBot = assertIs<GeneratedRoute.Form>(state.route).form
            assertNull(formAfterOtherBot.chatContext)
            assertEquals("", formAfterOtherBot.request)

            // Same account + same bot + same session works, supports toggle/remove/edit/restore/mode switch.
            val ownContext = extractChatDistillationContext(
                token = tokenA,
                botId = "abu",
                botName = "阿布",
                sessionId = "s-read",
                sessionTitle = "阅读清单",
                messages = listOf(
                    ChatMessage("m1", "记录书名和页数", "", "加一个新增表单和列表", "completed", "abu", "s-read"),
                    ChatMessage("m2", "再加上今日合计", "", "顶部展示今日阅读页数", "completed", "abu", "s-read"),
                ),
            )
            state.start(GenerationAction.NEW, "abu", chatContext = ownContext, focusedMessageId = "m2")
            val focusedForm = assertIs<GeneratedRoute.Form>(state.route).form
            assertEquals(setOf("m2"), focusedForm.selectedTurnIds)
            assertTrue(focusedForm.request.contains("今日合计"))
            assertFalse(focusedForm.request.contains("书名和页数"))

            // Toggle m1 in -> both included in chronological order.
            state.toggleDistillationTurn("m1")
            val bothForm = assertIs<GeneratedRoute.Form>(state.route).form
            assertEquals(setOf("m1", "m2"), bothForm.selectedTurnIds)
            assertTrue(bothForm.request.indexOf("书名和页数") < bothForm.request.indexOf("今日合计"))

            // Remove m2 -> only m1 stays.
            state.toggleDistillationTurn("m2")
            val oneForm = assertIs<GeneratedRoute.Form>(state.route).form
            assertEquals(setOf("m1"), oneForm.selectedTurnIds)
            assertFalse(oneForm.request.contains("今日合计"))

            // 1) Untouched mode switch NEW -> UPDATE -> NEW preserves typed NEW app name without losing it.
            val existingApp = GeneratedApp("gen-reading", "阅读记录", 1, 1, listOf(1))
            val secondApp = GeneratedApp("gen-water", "喝水打卡", 2, 3, listOf(1, 2))
            state.setForm(oneForm.copy(name = "我的书架"))
            state.switchFormMode(GenerationAction.UPDATE, existingApp)
            assertNull(state.pendingFormReplace)
            val untouchedUpdate = assertIs<GeneratedRoute.Form>(state.route).form
            assertEquals(GenerationAction.UPDATE, untouchedUpdate.action)
            assertEquals(existingApp, untouchedUpdate.target)
            assertEquals("我的书架", untouchedUpdate.name)
            assertTrue(untouchedUpdate.request.contains("阅读记录"))
            state.switchFormMode(GenerationAction.NEW)
            assertNull(state.pendingFormReplace)
            val backToNewUntouched = assertIs<GeneratedRoute.Form>(state.route).form
            assertEquals(GenerationAction.NEW, backToNewUntouched.action)
            assertEquals("我的书架", backToNewUntouched.name)
            assertFalse(backToNewUntouched.request.contains("生成新版本"))

            // 2) Manual request edit + mode/target switch requires explicit confirmation;
            // cancel preserves original mode/target/name/manual text; confirm rebuilds for new target.
            state.setForm(backToNewUntouched.copy(request = "我手动精简后的需求", requestEdited = true))
            state.switchFormMode(GenerationAction.UPDATE, existingApp)
            assertEquals(PendingFormReplace.SwitchMode(GenerationAction.UPDATE, existingApp), state.pendingFormReplace)
            assertEquals(GenerationAction.NEW, assertIs<GeneratedRoute.Form>(state.route).form.action)
            assertEquals("我的书架", assertIs<GeneratedRoute.Form>(state.route).form.name)
            assertEquals("我手动精简后的需求", assertIs<GeneratedRoute.Form>(state.route).form.request)

            state.cancelFormReplace()
            assertNull(state.pendingFormReplace)
            val afterCancelSwitch = assertIs<GeneratedRoute.Form>(state.route).form
            assertEquals(GenerationAction.NEW, afterCancelSwitch.action)
            assertNull(afterCancelSwitch.target)
            assertEquals("我的书架", afterCancelSwitch.name)
            assertEquals("我手动精简后的需求", afterCancelSwitch.request)

            state.switchFormMode(GenerationAction.UPDATE, existingApp)
            state.confirmFormReplace()
            val confirmedUpdate = assertIs<GeneratedRoute.Form>(state.route).form
            assertEquals(GenerationAction.UPDATE, confirmedUpdate.action)
            assertEquals(existingApp, confirmedUpdate.target)
            assertEquals("我的书架", confirmedUpdate.name)
            assertFalse(confirmedUpdate.requestEdited)
            assertTrue(confirmedUpdate.request.contains("阅读记录"))
            assertTrue(confirmedUpdate.request.contains("书名和页数"))

            // Switching target between two apps after manual edit also requires confirmation and preserves old target on cancel.
            state.setForm(confirmedUpdate.copy(request = "只给阅读记录的手工需求", requestEdited = true))
            state.switchFormMode(GenerationAction.UPDATE, secondApp)
            assertEquals(PendingFormReplace.SwitchMode(GenerationAction.UPDATE, secondApp), state.pendingFormReplace)
            assertEquals(existingApp, assertIs<GeneratedRoute.Form>(state.route).form.target)
            assertEquals("只给阅读记录的手工需求", assertIs<GeneratedRoute.Form>(state.route).form.request)
            state.cancelFormReplace()
            assertEquals(existingApp, assertIs<GeneratedRoute.Form>(state.route).form.target)
            assertEquals("只给阅读记录的手工需求", assertIs<GeneratedRoute.Form>(state.route).form.request)
            state.switchFormMode(GenerationAction.UPDATE, secondApp)
            state.confirmFormReplace()
            val switchedToSecond = assertIs<GeneratedRoute.Form>(state.route).form
            assertEquals(secondApp, switchedToSecond.target)
            assertTrue(switchedToSecond.request.contains("喝水打卡"))
            assertFalse(switchedToSecond.request.contains("只给阅读记录的手工需求"))

            // Restore distilled request requires explicit confirmation when manual text exists.
            state.setForm(switchedToSecond.copy(request = "再次手工改写", requestEdited = true))
            state.restoreDistilledRequest()
            assertEquals(PendingFormReplace.RestoreSelected, state.pendingFormReplace)
            assertEquals("再次手工改写", assertIs<GeneratedRoute.Form>(state.route).form.request)
            state.confirmFormReplace()
            assertNull(state.pendingFormReplace)
            val restoredForm = assertIs<GeneratedRoute.Form>(state.route).form
            assertFalse(restoredForm.requestEdited)
            assertTrue(restoredForm.request.contains("喝水打卡"))
            assertTrue(restoredForm.request.contains("书名和页数"))

            // Clear selection empties quoted request immediately when there are no manual edits.
            state.clearDistillationSelection()
            assertNull(state.pendingFormReplace)
            val clearedForm = assertIs<GeneratedRoute.Form>(state.route).form
            assertTrue(clearedForm.selectedTurnIds.isEmpty())
            assertEquals("", clearedForm.request)

            // Center creation without session still starts cleanly empty.
            state.start(GenerationAction.NEW, null, chatContext = null)
            val centerForm = assertIs<GeneratedRoute.Form>(state.route).form
            assertNull(centerForm.chatContext)
            assertNull(centerForm.botId)
            assertEquals("", centerForm.request)
            assertEquals("", centerForm.name)

            state.retire()
        } finally {
            http.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun manualEditProtectsAgainstSilentOverwriteOnToggleSelectAllClearAndTrim() = runBlocking<Unit> {
        withTimeout(15_000) {
            val root = Files.createTempDirectory("chat-distill-manual-guard").toFile()
            val http = createHealthHttpClient()
            val postBodies = CopyOnWriteArrayList<String>()
            val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
            val worker = thread(isDaemon = true, name = "miniapp-manual-guard-http") {
                while (!server.isClosed) {
                    val socket = try { server.accept() } catch (_: SocketException) { break }
                    try {
                        socket.soTimeout = 5000
                        val input = BufferedInputStream(socket.getInputStream())
                        fun readLine(): String? {
                            val buf = java.io.ByteArrayOutputStream()
                            while (true) {
                                val b = input.read()
                                if (b < 0) return if (buf.size() == 0) null else buf.toString("UTF-8")
                                if (b == '\n'.code) break
                                if (b != '\r'.code) buf.write(b)
                            }
                            return buf.toString("UTF-8")
                        }
                        val requestLine = readLine() ?: continue
                        val parts = requestLine.split(' ')
                        val method = parts[0]
                        val path = parts[1].substringBefore('?')
                        var contentLength = 0
                        while (true) {
                            val header = readLine() ?: break
                            if (header.isEmpty()) break
                            val colon = header.indexOf(':')
                            if (colon > 0 && header.substring(0, colon).equals("Content-Length", ignoreCase = true)) {
                                contentLength = header.substring(colon + 1).trim().toIntOrNull() ?: 0
                            }
                        }
                        val bodyBytes = ByteArray(contentLength)
                        var read = 0
                        while (read < contentLength) {
                            val n = input.read(bodyBytes, read, contentLength - read)
                            if (n <= 0) break
                            read += n
                        }
                        val body = bodyBytes.decodeToString()
                        fun reply(status: Int, text: String) {
                            val payload = text.encodeToByteArray()
                            val head = "HTTP/1.1 $status OK\r\nContent-Type: application/json\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n"
                            socket.getOutputStream().apply { write(head.encodeToByteArray()); write(payload); flush() }
                        }
                        if (method == "POST" && path == "/api/app-drafts") {
                            postBodies += body
                            val obj = Json.parseToJsonElement(body).jsonObject
                            val id = obj.getValue("id").jsonPrimitive.content
                            val botId = obj.getValue("botId").jsonPrimitive.content
                            val appId = obj.getValue("appId").jsonPrimitive.content
                            val name = JsonPrimitive(obj.getValue("name").jsonPrimitive.content).toString()
                            val req = JsonPrimitive(obj.getValue("request").jsonPrimitive.content).toString()
                            val baseVersion = obj.getValue("baseVersion").jsonPrimitive.content.toInt()
                            val json = """{"id":"$id","botId":"$botId","appId":"$appId","kind":"draft","status":"queued","name":$name,"request":$req,"baseVersion":$baseVersion}"""
                            reply(201, json)
                        } else if (method == "GET" && path.startsWith("/api/app-drafts/")) {
                            val last = Json.parseToJsonElement(postBodies.last()).jsonObject
                            val id = path.removePrefix("/api/app-drafts/")
                            val botId = last.getValue("botId").jsonPrimitive.content
                            val appId = last.getValue("appId").jsonPrimitive.content
                            val name = JsonPrimitive(last.getValue("name").jsonPrimitive.content).toString()
                            val req = JsonPrimitive(last.getValue("request").jsonPrimitive.content).toString()
                            val baseVersion = last.getValue("baseVersion").jsonPrimitive.content.toInt()
                            reply(200, """{"id":"$id","botId":"$botId","appId":"$appId","kind":"draft","status":"queued","name":$name,"request":$req,"baseVersion":$baseVersion}""")
                        } else {
                            reply(404, """{"error":"generated_not_found"}""")
                        }
                    } catch (_: Exception) {
                    } finally {
                        runCatching { socket.close() }
                    }
                }
            }
            try {
                val client = GeneratedAppsClient(http) { "http://127.0.0.1:${server.localPort}" }
                val state = GeneratedUiState(client, tokenA, root, GeneratedOfflineEntries(root.resolve("dir")))
                val existingApp = GeneratedApp("gen-read", "阅读记录", 1, 1, listOf(1))
                val context = extractChatDistillationContext(
                    token = tokenA,
                    botId = "abu",
                    botName = "阿布",
                    sessionId = "s-guard",
                    sessionTitle = "工具讨论",
                    messages = listOf(
                        ChatMessage("m1", "保留第一轮：书名和页数", "", "第一轮回复", "completed", "abu", "s-guard"),
                        ChatMessage("m2", "待去除第二轮：不要发这段私密备注", "", "第二轮回复", "completed", "abu", "s-guard"),
                        ChatMessage("m3", "第三轮：深浅主题", "", "第三轮回复", "completed", "abu", "s-guard"),
                    ),
                )

                state.start(GenerationAction.UPDATE, "abu", target = existingApp, chatContext = context)
                // Narrow selection to m1 + m2 while untouched, then hand-edit request.
                state.toggleDistillationTurn("m3")
                assertNull(state.pendingFormReplace)
                val beforeEdit = assertIs<GeneratedRoute.Form>(state.route).form
                assertEquals(setOf("m1", "m2"), beforeEdit.selectedTurnIds)

                val manualText = "我的手工补充需求：" + beforeEdit.request
                state.setForm(beforeEdit.copy(request = manualText, requestEdited = true))

                // 1) Toggle (remove m2) MUST NOT silently overwrite request or deselect m2; must ask confirmation.
                state.toggleDistillationTurn("m2")
                assertEquals(PendingFormReplace.ToggleTurn("m2"), state.pendingFormReplace)
                assertFalse(state.canGenerate(assertIs<GeneratedRoute.Form>(state.route).form))
                assertEquals(manualText, assertIs<GeneratedRoute.Form>(state.route).form.request)
                assertEquals(setOf("m1", "m2"), assertIs<GeneratedRoute.Form>(state.route).form.selectedTurnIds)
                assertEquals(GenerationAction.UPDATE, assertIs<GeneratedRoute.Form>(state.route).form.action)
                assertEquals(existingApp, assertIs<GeneratedRoute.Form>(state.route).form.target)

                // Cancel preserves original text, selection, mode/target, and invokes ZERO AI requests.
                state.cancelFormReplace()
                assertNull(state.pendingFormReplace)
                val afterCancelToggle = assertIs<GeneratedRoute.Form>(state.route).form
                assertEquals(manualText, afterCancelToggle.request)
                assertEquals(setOf("m1", "m2"), afterCancelToggle.selectedTurnIds)
                assertEquals(GenerationAction.UPDATE, afterCancelToggle.action)
                assertEquals(existingApp, afterCancelToggle.target)
                assertEquals(0, postBodies.size)

                // 2) Select all MUST ask confirmation; cancel preserves manual text & original selection.
                state.selectAllDistillationTurns()
                assertEquals(PendingFormReplace.SelectAll, state.pendingFormReplace)
                assertEquals(manualText, assertIs<GeneratedRoute.Form>(state.route).form.request)
                assertEquals(setOf("m1", "m2"), assertIs<GeneratedRoute.Form>(state.route).form.selectedTurnIds)
                state.cancelFormReplace()
                assertEquals(manualText, assertIs<GeneratedRoute.Form>(state.route).form.request)
                assertEquals(setOf("m1", "m2"), assertIs<GeneratedRoute.Form>(state.route).form.selectedTurnIds)

                // 3) Clear selection MUST ask confirmation; cancel preserves manual text & selection.
                state.clearDistillationSelection()
                assertEquals(PendingFormReplace.ClearSelection, state.pendingFormReplace)
                assertEquals(manualText, assertIs<GeneratedRoute.Form>(state.route).form.request)
                assertEquals(setOf("m1", "m2"), assertIs<GeneratedRoute.Form>(state.route).form.selectedTurnIds)
                state.cancelFormReplace()
                assertEquals(manualText, assertIs<GeneratedRoute.Form>(state.route).form.request)

                // 4) Over-limit manual text + trim MUST ask confirmation; cancel preserves full manual text.
                val longManual = "手工开头：" + "📚".repeat(4010) + "手工结尾"
                state.setForm(afterCancelToggle.copy(request = longManual, requestEdited = true))
                state.trimFormRequest()
                assertEquals(PendingFormReplace.TrimToLimit, state.pendingFormReplace)
                assertEquals(longManual, assertIs<GeneratedRoute.Form>(state.route).form.request)
                state.cancelFormReplace()
                assertEquals(longManual, assertIs<GeneratedRoute.Form>(state.route).form.request)
                state.trimFormRequest()
                state.confirmFormReplace()
                val trimmedManual = assertIs<GeneratedRoute.Form>(state.route).form
                assertEquals(GENERATED_REQUEST_MAX_CODE_POINTS, codePointLength(trimmedManual.request))
                assertFalse(hasLoneSurrogate(trimmedManual.request))
                assertEquals(codePointLength(longManual), trimmedManual.trimmedFromCodePoints)

                // 5) Restore manual text, then confirm removing m2 -> m2 is truly gone from BOTH selection and submitted payload!
                state.setForm(afterCancelToggle.copy(request = manualText, requestEdited = true))
                state.toggleDistillationTurn("m2")
                assertEquals(PendingFormReplace.ToggleTurn("m2"), state.pendingFormReplace)
                state.confirmFormReplace()
                val afterConfirmRemove = assertIs<GeneratedRoute.Form>(state.route).form
                assertEquals(setOf("m1"), afterConfirmRemove.selectedTurnIds)
                assertTrue(afterConfirmRemove.request.contains("保留第一轮"))
                assertFalse(afterConfirmRemove.request.contains("待去除第二轮"))
                assertFalse(afterConfirmRemove.request.contains("我的手工补充需求"))
                assertEquals(0, postBodies.size)

                // Submit after confirming removal -> actual DraftRequest payload contains ONLY m1, zero m2!
                state.submit(afterConfirmRemove)
                assertEquals(1, postBodies.size)
                val sentRequest = Json.parseToJsonElement(postBodies[0]).jsonObject.getValue("request").jsonPrimitive.content
                assertTrue(sentRequest.contains("保留第一轮"))
                assertFalse(sentRequest.contains("待去除第二轮"))

                // 6) Confirm clear selection clears BOTH selection and manual text; back discard confirmation guard works.
                state.start(GenerationAction.NEW, "abu", chatContext = context)
                val secondForm = assertIs<GeneratedRoute.Form>(state.route).form.copy(name = "阅读工具", request = "独立手写需求", requestEdited = true)
                state.setForm(secondForm)
                assertTrue(state.needsDiscardFormConfirmation)
                state.clearDistillationSelection()
                assertEquals(PendingFormReplace.ClearSelection, state.pendingFormReplace)
                state.confirmFormReplace()
                val cleared = assertIs<GeneratedRoute.Form>(state.route).form
                assertTrue(cleared.selectedTurnIds.isEmpty())
                assertEquals("", cleared.request)
                assertFalse(state.canGenerate(cleared))
                // Confirming back discards form without calling AI.
                state.back()
                assertEquals(GeneratedRoute.Center, state.route)
                assertEquals(1, postBodies.size)

                state.retire()
            } finally {
                runCatching { server.close() }
                worker.join(2000)
                http.close()
                root.deleteRecursively()
            }
        }
    }

    @Test
    fun manuallyClearedOrWhitespaceRequestStillRequiresConfirmationAndCannotSubmit() {
        val root = Files.createTempDirectory("chat-distill-empty-edit").toFile()
        val http = createHealthHttpClient()
        try {
            val client = GeneratedAppsClient(http) { "http://127.0.0.1:1" }
            val state = GeneratedUiState(client, tokenA, root, GeneratedOfflineEntries(root.resolve("dir")))
            val appA = GeneratedApp("gen-read", "阅读记录", 1, 1, listOf(1))
            val appB = GeneratedApp("gen-water", "喝水打卡", 2, 3, listOf(1, 2))
            val context = extractChatDistillationContext(
                token = tokenA,
                botId = "abu",
                botName = "阿布",
                sessionId = "s-empty",
                sessionTitle = "工具讨论",
                messages = listOf(
                    ChatMessage("m1", "第一轮需求", "", "第一轮回复", "completed", "abu", "s-empty"),
                    ChatMessage("m2", "第二轮需求", "", "第二轮回复", "completed", "abu", "s-empty"),
                ),
            )

            // 1) Never-edited initial empty form (e.g. center creation with no session) requires NO confirmation.
            state.start(GenerationAction.NEW, "abu", chatContext = null)
            val emptyInitial = assertIs<GeneratedRoute.Form>(state.route).form
            assertFalse(emptyInitial.requestEdited)
            assertEquals("", emptyInitial.request)
            assertFalse(state.canGenerate(emptyInitial.copy(name = "空应用")))
            state.switchFormMode(GenerationAction.UPDATE, appA)
            assertNull(state.pendingFormReplace)
            assertEquals(GenerationAction.UPDATE, assertIs<GeneratedRoute.Form>(state.route).form.action)

            // 2) Explicitly emptied request ("", requestEdited = true) MUST require confirmation on mode switch and toggle.
            state.start(GenerationAction.NEW, "abu", chatContext = context)
            val started = assertIs<GeneratedRoute.Form>(state.route).form
            val emptied = started.copy(name = "阅读工具", request = "", requestEdited = true)
            state.setForm(emptied)
            assertFalse(state.canGenerate(emptied), "Explicitly emptied draft must never be submittable")

            // Switching to UPDATE target must NOT silently resurrect deleted quotes.
            state.switchFormMode(GenerationAction.UPDATE, appA)
            assertEquals(PendingFormReplace.SwitchMode(GenerationAction.UPDATE, appA), state.pendingFormReplace)
            assertEquals(GenerationAction.NEW, assertIs<GeneratedRoute.Form>(state.route).form.action)
            assertEquals("", assertIs<GeneratedRoute.Form>(state.route).form.request)
            state.cancelFormReplace()
            val afterCancelEmptySwitch = assertIs<GeneratedRoute.Form>(state.route).form
            assertEquals(GenerationAction.NEW, afterCancelEmptySwitch.action)
            assertEquals("阅读工具", afterCancelEmptySwitch.name)
            assertEquals("", afterCancelEmptySwitch.request)
            assertTrue(afterCancelEmptySwitch.requestEdited)
            assertFalse(state.canGenerate(afterCancelEmptySwitch))

            // Confirming switch applies new target and rebuilds from selected turns.
            state.switchFormMode(GenerationAction.UPDATE, appA)
            state.confirmFormReplace()
            val afterConfirmEmptySwitch = assertIs<GeneratedRoute.Form>(state.route).form
            assertEquals(GenerationAction.UPDATE, afterConfirmEmptySwitch.action)
            assertEquals(appA, afterConfirmEmptySwitch.target)
            assertFalse(afterConfirmEmptySwitch.requestEdited)
            assertTrue(afterConfirmEmptySwitch.request.contains("阅读记录"))
            assertTrue(afterConfirmEmptySwitch.request.contains("第一轮需求"))

            // Re-empty and toggle a turn -> requires confirmation; cancel preserves "", confirm removes m2 and rebuilds.
            state.setForm(afterConfirmEmptySwitch.copy(request = "", requestEdited = true))
            assertFalse(state.canGenerate(assertIs<GeneratedRoute.Form>(state.route).form))
            state.toggleDistillationTurn("m2")
            assertEquals(PendingFormReplace.ToggleTurn("m2"), state.pendingFormReplace)
            assertEquals("", assertIs<GeneratedRoute.Form>(state.route).form.request)
            assertEquals(setOf("m1", "m2"), assertIs<GeneratedRoute.Form>(state.route).form.selectedTurnIds)
            state.cancelFormReplace()
            assertEquals("", assertIs<GeneratedRoute.Form>(state.route).form.request)
            assertEquals(setOf("m1", "m2"), assertIs<GeneratedRoute.Form>(state.route).form.selectedTurnIds)
            assertFalse(state.canGenerate(assertIs<GeneratedRoute.Form>(state.route).form))
            state.toggleDistillationTurn("m2")
            state.confirmFormReplace()
            val afterConfirmEmptyToggle = assertIs<GeneratedRoute.Form>(state.route).form
            assertEquals(setOf("m1"), afterConfirmEmptyToggle.selectedTurnIds)
            assertTrue(afterConfirmEmptyToggle.request.contains("第一轮需求"))
            assertFalse(afterConfirmEmptyToggle.request.contains("第二轮需求"))

            // 3) Whitespace-only edited request ("   \n\t ", requestEdited = true) MUST also require confirmation and cannot submit.
            val whitespaceText = "   \n\t "
            state.setForm(afterConfirmEmptyToggle.copy(request = whitespaceText, requestEdited = true))
            val wsForm = assertIs<GeneratedRoute.Form>(state.route).form
            assertFalse(state.canGenerate(wsForm), "Whitespace-only draft must never be submittable")

            // Target switch with whitespace draft -> cancel preserves appA and whitespace; confirm switches to appB.
            state.switchFormMode(GenerationAction.UPDATE, appB)
            assertEquals(PendingFormReplace.SwitchMode(GenerationAction.UPDATE, appB), state.pendingFormReplace)
            state.cancelFormReplace()
            val afterCancelWsSwitch = assertIs<GeneratedRoute.Form>(state.route).form
            assertEquals(appA, afterCancelWsSwitch.target)
            assertEquals(whitespaceText, afterCancelWsSwitch.request)
            assertFalse(state.canGenerate(afterCancelWsSwitch))

            state.switchFormMode(GenerationAction.UPDATE, appB)
            state.confirmFormReplace()
            val afterConfirmWsSwitch = assertIs<GeneratedRoute.Form>(state.route).form
            assertEquals(appB, afterConfirmWsSwitch.target)
            assertTrue(afterConfirmWsSwitch.request.contains("喝水打卡"))
            assertTrue(afterConfirmWsSwitch.request.contains("第一轮需求"))

            // Toggle/selectAll with whitespace draft -> cancel preserves whitespace & selection; confirm applies.
            state.setForm(afterConfirmWsSwitch.copy(request = whitespaceText, requestEdited = true))
            state.selectAllDistillationTurns()
            assertEquals(PendingFormReplace.SelectAll, state.pendingFormReplace)
            state.cancelFormReplace()
            assertEquals(whitespaceText, assertIs<GeneratedRoute.Form>(state.route).form.request)
            assertEquals(setOf("m1"), assertIs<GeneratedRoute.Form>(state.route).form.selectedTurnIds)
            assertFalse(state.canGenerate(assertIs<GeneratedRoute.Form>(state.route).form))
            state.selectAllDistillationTurns()
            state.confirmFormReplace()
            val afterConfirmWsSelectAll = assertIs<GeneratedRoute.Form>(state.route).form
            assertEquals(setOf("m1", "m2"), afterConfirmWsSelectAll.selectedTurnIds)
            assertTrue(afterConfirmWsSelectAll.request.contains("第二轮需求"))

            // Confirming clearSelection resets to an unedited empty state -> subsequent toggle needs NO confirmation.
            state.clearDistillationSelection()
            assertNull(state.pendingFormReplace)
            assertEquals("", assertIs<GeneratedRoute.Form>(state.route).form.request)
            assertFalse(assertIs<GeneratedRoute.Form>(state.route).form.requestEdited)
            state.toggleDistillationTurn("m1")
            assertNull(state.pendingFormReplace)
            assertEquals(setOf("m1"), assertIs<GeneratedRoute.Form>(state.route).form.selectedTurnIds)

            state.retire()
        } finally {
            http.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun overLimitDistilledRequestIsVisibleBlockedUntilTrimmedAndNeverSplitsCodePoint() {
        val root = Files.createTempDirectory("chat-distill-limit").toFile()
        val http = createHealthHttpClient()
        try {
            val client = GeneratedAppsClient(http) { "http://127.0.0.1:1" }
            val state = GeneratedUiState(client, tokenA, root, GeneratedOfflineEntries(root.resolve("dir")))
            val hugeQuestion = "阅读需求：" + "📚".repeat(4100)
            val context = extractChatDistillationContext(
                token = tokenA,
                botId = "abu",
                botName = "阿布",
                sessionId = "s-long",
                sessionTitle = "超长讨论",
                messages = listOf(ChatMessage("m1", hugeQuestion, "", "好的", "completed", "abu", "s-long")),
            )

            state.start(GenerationAction.NEW, "abu", chatContext = context)
            val initial = assertIs<GeneratedRoute.Form>(state.route).form
            assertTrue(codePointLength(initial.request) > GENERATED_REQUEST_MAX_CODE_POINTS)
            // Even with a valid name, over-limit request MUST block submission.
            val named = initial.copy(name = "阅读记录")
            state.setForm(named)
            assertFalse(state.canGenerate(named))

            // Explicit bounded trim brings request within 4000 code points safely and records original count.
            state.trimFormRequest()
            val trimmed = assertIs<GeneratedRoute.Form>(state.route).form
            assertEquals(GENERATED_REQUEST_MAX_CODE_POINTS, codePointLength(trimmed.request))
            assertFalse(hasLoneSurrogate(trimmed.request))
            assertEquals(codePointLength(initial.request), trimmed.trimmedFromCodePoints)
            assertTrue(state.canGenerate(trimmed))

            state.retire()
        } finally {
            http.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun stage1FailureClassificationDistinguishesSafeReasonsWithoutEchoingRawErrors() {
        fun failedJob(error: String?, status: String = "failed") = GeneratedJob(
            summary = GeneratedJobSummary("job-1", "abu", "gen-read", "draft", status, "阅读记录"),
            request = "记录书名、日期和页数",
            baseVersion = 0,
            error = error,
            manifest = null,
            proposal = null,
            publishedVersion = null,
        )

        val timeout = classifyGeneratedJobFailure(failedJob("model_timeout"))
        assertEquals(GeneratedJobFailureCategory.TIMEOUT, timeout.category)
        assertEquals("等待模型超时", timeout.title)
        assertTrue(timeout.nextStepHint.contains("刷新原任务"))
        assertTrue(timeout.nextStepHint.contains("新建任务"))

        for (code in listOf("invalid_generated_output", "model_output_truncated", "model_incomplete_output", "model_invalid_response")) {
            val invalid = classifyGeneratedJobFailure(failedJob(code))
            assertEquals(GeneratedJobFailureCategory.INVALID_OUTPUT, invalid.category, "Expected INVALID_OUTPUT for $code")
            assertEquals("返回内容未通过校验", invalid.title)
            assertTrue(invalid.nextStepHint.contains("刷新原任务"))
            assertTrue(invalid.nextStepHint.contains("新建任务"))
        }

        for (code in listOf("model_connection_failed", "model_http_429", "model_http_502", "model_http_503", "model_failed")) {
            val unavailable = classifyGeneratedJobFailure(failedJob(code))
            assertEquals(GeneratedJobFailureCategory.SERVICE_UNAVAILABLE, unavailable.category, "Expected SERVICE_UNAVAILABLE for $code")
            assertEquals("服务暂不可用", unavailable.title)
        }

        val storage = classifyGeneratedJobFailure(failedJob("generated_storage_limit"))
        assertEquals(GeneratedJobFailureCategory.STORAGE_LIMIT, storage.category)

        val interrupted = classifyGeneratedJobFailure(failedJob("interrupted", status = "interrupted"))
        assertEquals(GeneratedJobFailureCategory.INTERRUPTED, interrupted.category)

        val cancelled = classifyGeneratedJobFailure(failedJob(null, status = "cancelled"))
        assertEquals(GeneratedJobFailureCategory.CANCELLED, cancelled.category)

        // Unknown / raw upstream secret text must NEVER be echoed in title, detail, or hint.
        val rawSecret = "upstream_raw_error_sk-live-secret-9999_<html>model_dump</html>"
        val unknown = classifyGeneratedJobFailure(failedJob(rawSecret))
        assertEquals(GeneratedJobFailureCategory.SERVICE_UNAVAILABLE, unknown.category)
        assertFalse(unknown.title.contains("sk-live"))
        assertFalse(unknown.detail.contains("sk-live"))
        assertFalse(unknown.nextStepHint.contains("sk-live"))
        assertFalse(unknown.detail.contains("model_dump"))
    }

    @Test
    fun endToEndLocalStubVerifiesDistillSubmitFailuresRefreshRedoRetryAndIndependentOpen() = runBlocking<Unit> {
        withTimeout(15_000) {
        val root = Files.createTempDirectory("chat-distill-e2e").toFile()
        val http = createHealthHttpClient()
        val postDraftRequests = CopyOnWriteArrayList<String>()
        val getJobRequests = CopyOnWriteArrayList<String>()
        val jobBodies = mutableMapOf<String, String>()
        var failNextCreateWithReset = false
        var nextDraftBehavior = "timeout" // "timeout" | "invalid" | "ready"
        var publishedAppReady = false

        val html = "<!doctype html><html><head><link rel=\"stylesheet\" href=\"./app.css\"></head><body><h1>阅读记录</h1><script src=\"./app.js\"></script></body></html>"
        val css = "body { font-family: sans-serif; }"
        val js = "window.addEventListener('message', function(e){ if(e.data==='abu-generated-v1'&&e.ports&&e.ports.length===1){ var p=e.ports[0]; p.onmessage=function(){}; p.start(); p.postMessage(JSON.stringify(['read'])); } });"
        fun sha256(raw: String) = MessageDigest.getInstance("SHA-256").digest(raw.encodeToByteArray()).toHexString()
        val hHtml = sha256(html)
        val hCss = sha256(css)
        val hJs = sha256(js)
        val bundleHash = sha256(hHtml + hCss + hJs)
        fun manifestJson(appId: String, version: Int) = """
            {
              "schemaVersion": 1,
              "appId": "$appId",
              "version": $version,
              "hash": "$bundleHash",
              "entry": "index.html",
              "assets": [
                {"path":"index.html","mime":"text/html; charset=utf-8","size":${html.encodeToByteArray().size},"sha256":"$hHtml"},
                {"path":"app.css","mime":"text/css; charset=utf-8","size":${css.encodeToByteArray().size},"sha256":"$hCss"},
                {"path":"app.js","mime":"text/javascript; charset=utf-8","size":${js.encodeToByteArray().size},"sha256":"$hJs"}
              ]
            }
        """.trimIndent()

        var publishedAppId = ""
        var publishedAppName = ""

        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val worker = thread(isDaemon = true, name = "miniapp-stub-http") {
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (_: SocketException) {
                    break
                }
                try {
                    socket.soTimeout = 5000
                    val input = BufferedInputStream(socket.getInputStream())
                    fun readLine(): String? {
                        val buf = java.io.ByteArrayOutputStream()
                        while (true) {
                            val b = input.read()
                            if (b < 0) return if (buf.size() == 0) null else buf.toString("UTF-8")
                            if (b == '\n'.code) break
                            if (b != '\r'.code) buf.write(b)
                        }
                        return buf.toString("UTF-8")
                    }
                    val requestLine = readLine() ?: continue
                    val parts = requestLine.split(' ')
                    val method = parts[0]
                    val path = parts[1].substringBefore('?')
                    var contentLength = 0
                    while (true) {
                        val header = readLine() ?: break
                        if (header.isEmpty()) break
                        val colon = header.indexOf(':')
                        if (colon > 0 && header.substring(0, colon).equals("Content-Length", ignoreCase = true)) {
                            contentLength = header.substring(colon + 1).trim().toIntOrNull() ?: 0
                        }
                    }
                    val bodyBytes = ByteArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = input.read(bodyBytes, read, contentLength - read)
                        if (n <= 0) break
                        read += n
                    }
                    val body = bodyBytes.decodeToString()
                    fun reply(status: Int, text: String, contentType: String = "application/json") {
                        val payload = text.encodeToByteArray()
                        val reason = when (status) {
                            200 -> "OK"
                            201 -> "Created"
                            else -> "Not Found"
                        }
                        val head = "HTTP/1.1 $status $reason\r\n" +
                            "Content-Type: $contentType\r\n" +
                            "Content-Length: ${payload.size}\r\n" +
                            "Connection: close\r\n\r\n"
                        val out = socket.getOutputStream()
                        out.write(head.encodeToByteArray())
                        out.write(payload)
                        out.flush()
                    }
                    when {
                        method == "POST" && path == "/api/app-drafts" -> {
                            postDraftRequests += body
                            if (failNextCreateWithReset) {
                                failNextCreateWithReset = false
                                socket.close()
                                continue
                            }
                            val obj = Json.parseToJsonElement(body).jsonObject
                            val id = obj.getValue("id").jsonPrimitive.content
                            val botId = obj.getValue("botId").jsonPrimitive.content
                            val appId = obj.getValue("appId").jsonPrimitive.content
                            val name = obj.getValue("name").jsonPrimitive.content
                            val req = obj.getValue("request").jsonPrimitive.content
                            val baseVersion = obj.getValue("baseVersion").jsonPrimitive.content.toInt()
                            val encodedReq = JsonPrimitive(req).toString()
                            val encodedName = JsonPrimitive(name).toString()
                            val stored = when (nextDraftBehavior) {
                                "timeout" -> """{"id":"$id","botId":"$botId","appId":"$appId","kind":"draft","status":"failed","name":$encodedName,"request":$encodedReq,"baseVersion":$baseVersion,"error":"model_timeout"}"""
                                "invalid" -> """{"id":"$id","botId":"$botId","appId":"$appId","kind":"draft","status":"failed","name":$encodedName,"request":$encodedReq,"baseVersion":$baseVersion,"error":"invalid_generated_output"}"""
                                else -> {
                                    publishedAppId = appId
                                    publishedAppName = name
                                    """{"id":"$id","botId":"$botId","appId":"$appId","kind":"draft","status":"ready","name":$encodedName,"request":$encodedReq,"baseVersion":$baseVersion,"hash":"$bundleHash","manifest":${manifestJson(appId, 0)}}"""
                                }
                            }
                            jobBodies[id] = stored
                            reply(201, stored)
                        }
                        method == "GET" && path == "/api/app-drafts" -> {
                            reply(200, """{"jobs":[],"modelConfigured":true}""")
                        }
                        method == "GET" && path.startsWith("/api/app-drafts/") && !path.contains("/assets/") -> {
                            val id = path.removePrefix("/api/app-drafts/")
                            getJobRequests += id
                            reply(200, requireNotNull(jobBodies[id]))
                        }
                        method == "GET" && path.contains("/assets/") -> {
                            val assetPath = path.substringAfter("/assets/")
                            val (content, mime) = when (assetPath) {
                                "index.html" -> html to "text/html; charset=utf-8"
                                "app.css" -> css to "text/css; charset=utf-8"
                                else -> js to "text/javascript; charset=utf-8"
                            }
                            reply(200, content, mime)
                        }
                        method == "POST" && path.endsWith("/publish") -> {
                            publishedAppReady = true
                            reply(200, """{"appId":"$publishedAppId","version":1,"revision":1}""")
                        }
                        method == "GET" && path == "/api/generated-apps" -> {
                            val encodedName = JsonPrimitive(publishedAppName).toString()
                            val list = if (publishedAppReady) """[{"id":"$publishedAppId","name":$encodedName,"currentVersion":1,"revision":1,"versions":[1]}]""" else "[]"
                            reply(200, """{"apps":$list}""")
                        }
                        method == "GET" && path.matches(Regex("/api/generated-apps/[^/]+/versions/1")) -> {
                            val appId = path.removePrefix("/api/generated-apps/").substringBefore("/versions/")
                            reply(200, manifestJson(appId, 1))
                        }
                        method == "POST" && path.endsWith("/session") -> {
                            reply(200, """{"appToken":"app_tok_123456","expiresAt":"2026-11-30T12:00:00Z"}""")
                        }
                        method == "GET" && path.endsWith("/data") -> {
                            reply(200, """{"revision":0,"document":{}}""")
                        }
                        else -> reply(404, """{"error":"generated_not_found"}""")
                    }
                } catch (_: Exception) {
                } finally {
                    runCatching { socket.close() }
                }
            }
        }
        try {
            val baseUrl = "http://127.0.0.1:${server.localPort}"
            val client = GeneratedAppsClient(http) { baseUrl }
            val state = GeneratedUiState(client, tokenA, root, GeneratedOfflineEntries(root.resolve("dir")))

            // 1) Distill from chat: NO network call until explicit submit().
            val chatContext = extractChatDistillationContext(
                token = tokenA,
                botId = "abu",
                botName = "阿布",
                sessionId = "s-read",
                sessionTitle = "阅读记录",
                messages = listOf(
                    ChatMessage("m1", "输入书名、日期和页数", "", "并展示今日页数合计", "completed", "abu", "s-read"),
                ),
            )
            state.start(GenerationAction.NEW, "abu", chatContext = chatContext)
            val initialForm = assertIs<GeneratedRoute.Form>(state.route).form.copy(name = "阅读记录")
            state.setForm(initialForm)
            assertEquals(0, postDraftRequests.size, "Opening and editing form must never invoke AI")

            // 2) Submit -> local stub triggers model_timeout (no manifest, cannot preview).
            nextDraftBehavior = "timeout"
            state.submit(initialForm)
            assertEquals(1, postDraftRequests.size)
            val timeoutJob = assertNotNull(state.job)
            assertEquals("failed", timeoutJob.summary.status)
            assertNull(timeoutJob.manifest)
            assertEquals(GeneratedJobFailureCategory.TIMEOUT, classifyGeneratedJobFailure(timeoutJob).category)

            // Failed draft cannot enter preview or publish.
            state.preview(timeoutJob)
            assertTrue(state.route is GeneratedRoute.Job, "Failed draft without manifest must not open preview")
            assertNotNull(state.notice)

            // Refresh original task ONLY calls GET, NEVER POST.
            val postsBeforeRefresh = postDraftRequests.size
            val getsBeforeRefresh = getJobRequests.size
            state.seeJob(timeoutJob.summary.id)
            assertEquals(postsBeforeRefresh, postDraftRequests.size)
            assertEquals(getsBeforeRefresh + 1, getJobRequests.size)

            // Explicit redo opens Form WITHOUT calling POST until user explicitly submits.
            state.redo(timeoutJob)
            val redoForm = assertIs<GeneratedRoute.Form>(state.route).form
            assertEquals(postsBeforeRefresh, postDraftRequests.size)
            assertEquals(timeoutJob.request, redoForm.request)

            // 3) Submit explicit new task -> local stub triggers invalid_generated_output.
            nextDraftBehavior = "invalid"
            state.submit(redoForm)
            assertEquals(2, postDraftRequests.size)
            val invalidJob = assertNotNull(state.job)
            assertNotEquals(timeoutJob.summary.id, invalidJob.summary.id)
            assertEquals(GeneratedJobFailureCategory.INVALID_OUTPUT, classifyGeneratedJobFailure(invalidJob).category)
            assertNull(invalidJob.manifest)

            // 4) Unconfirmed submit (connection reset) -> retryGeneration() reuses EXACT original id & request!
            state.redo(invalidJob)
            val thirdForm = assertIs<GeneratedRoute.Form>(state.route).form
            failNextCreateWithReset = true
            nextDraftBehavior = "ready"
            state.submit(thirdForm)
            assertNotNull(state.generation.pending)
            assertEquals(3, postDraftRequests.size)

            state.retryGeneration()
            assertNull(state.generation.pending)
            assertEquals(4, postDraftRequests.size)
            assertEquals(postDraftRequests[2], postDraftRequests[3], "Retry must resubmit exact original id and payload")

            val readyJob = assertNotNull(state.job)
            assertEquals("ready", readyJob.summary.status)
            assertNotNull(readyJob.manifest)

            // 5) Preview -> native confirm publish -> independently open installed app with ZERO new draft POSTs.
            state.preview(readyJob)
            val previewPage = assertNotNull(state.page).page
            state.acceptPreview(previewPage)
            val intent = assertNotNull(state.preparePublication(readyJob))
            state.publish(intent)
            assertTrue(publishedAppReady)
            assertEquals(4, postDraftRequests.size)

            // Return to center (no chat session) and open installed app independently: zero model/draft calls.
            state.center()
            state.refreshCenter()
            val installed = state.apps.single()
            assertEquals("阅读记录", installed.name)
            state.open(installed)
            val openedView = assertIs<GeneratedRoute.View>(state.route)
            assertNull(openedView.previewJob)
            assertEquals(installed.id, openedView.appId)
            assertEquals(4, postDraftRequests.size, "Opening an installed miniapp must never call AI")

            // 6) Distill follow-up session into UPDATE for the selected installed app (baseVersion = 1).
            val updateContext = extractChatDistillationContext(
                token = tokenA,
                botId = "abu",
                botName = "阿布",
                sessionId = "s-read-v2",
                sessionTitle = "按书名汇总",
                messages = listOf(
                    ChatMessage("u1", "增加按书名汇总总页数", "", "可以在底部新增汇总卡片", "completed", "abu", "s-read-v2"),
                ),
            )
            state.start(GenerationAction.UPDATE, "abu", target = installed, chatContext = updateContext)
            val updateForm = assertIs<GeneratedRoute.Form>(state.route).form
            assertEquals(GenerationAction.UPDATE, updateForm.action)
            assertEquals(installed, updateForm.target)
            assertTrue(updateForm.request.contains("按书名汇总"))
            assertEquals(4, postDraftRequests.size)
            nextDraftBehavior = "ready"
            state.submit(updateForm)
            assertEquals(5, postDraftRequests.size)
            val updateBody = Json.parseToJsonElement(postDraftRequests[4]).jsonObject
            assertEquals(installed.id, updateBody.getValue("appId").jsonPrimitive.content)
            assertEquals("1", updateBody.getValue("baseVersion").jsonPrimitive.content)
            assertTrue(updateBody.getValue("request").jsonPrimitive.content.contains("按书名汇总"))

            state.retire()
        } finally {
            runCatching { server.close() }
            worker.join(2000)
            http.close()
            root.deleteRecursively()
        }
        }
    }
}
