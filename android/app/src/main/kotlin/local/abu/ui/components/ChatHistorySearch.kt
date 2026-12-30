package local.abu.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import local.abu.data.Bot
import local.abu.data.ChatClient
import local.abu.data.ChatException
import local.abu.data.ChatMessage
import local.abu.data.ChatSearchFilter
import local.abu.data.ChatSearchHit
import local.abu.data.DEFAULT_SESSION_ID
import local.abu.ui.model.memoryCommandBody
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

private fun dateBoundary(date: String, zone: ZoneId): Instant? =
    date.trim().takeIf { it.isNotEmpty() }?.let {
        require(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}").matches(it) && !it.startsWith("0000"))
        LocalDate.parse(it).atStartOfDay(zone).toInstant()
    }

internal fun historySearchFilter(
    query: String, botId: String, sessionId: String?, from: String, to: String, zone: ZoneId,
): ChatSearchFilter {
    val text = query.trim()
    require(text.codePointCount(0, text.length) in 1..120 && text.none(Char::isISOControl))
    val start = dateBoundary(from, zone)
    val end = dateBoundary(to, zone)
    require(start == null || end == null || start < end)
    return ChatSearchFilter(text, botId, sessionId, start?.toString(), end?.toString())
}

private fun String.simpleLowercase() = buildString {
    this@simpleLowercase.codePoints().forEach { appendCodePoint(Character.toLowerCase(it)) }
}

private fun isPrivateHistoryCommand(content: String): Boolean {
    if (memoryCommandBody(content) != null) return true
    val text = content.trim()
    return listOf("记住", "记住这个", "忘记", "忘记这个").any { verb ->
        if (!text.startsWith(verb)) false else {
            val rest = text.removePrefix(verb)
            rest.trim { it in " 。！!?？.、，," }.isEmpty() || rest.startsWith(':') ||
                rest.startsWith('：') || rest.trim() != rest
        }
    }
}

internal fun matchesFreshHistoryHit(message: ChatMessage, hit: ChatSearchHit, filter: ChatSearchFilter): Boolean {
    if (message.id != hit.messageId || message.botId != hit.botId.ifEmpty { filter.botId } || message.sessionId != hit.sessionId ||
        message.createdAt != hit.createdAt || message.materialName.isNotEmpty() || message.quoteId.isNotEmpty() ||
        message.reminderPlanId.isNotEmpty() || message.taskDeliveryId.isNotEmpty() || message.usesSource ||
        message.isDocumentTurn || isPrivateHistoryCommand(message.content)
    ) return false
    if (filter.bookmarked && !message.bookmarked) return false
    val matched = when (hit.match) {
        "content" -> message.content
        "reply" -> message.reply.takeIf { message.replyStatus == "completed" } ?: return false
        else -> return false
    }
    return matched.simpleLowercase().contains(filter.query.simpleLowercase())
}

@Composable
internal fun ChatHistorySearch(
    client: ChatClient,
    token: String,
    bot: Bot,
    bots: List<Bot>,
    sessionId: String,
    initialQuery: String,
    sessionTitle: (String, String) -> String,
    isCurrent: () -> Boolean,
    onUnauthorized: () -> Unit,
    onLocate: (ChatMessage) -> Unit,
    bookmarks: Boolean = false,
    onClose: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    val fieldFocus = remember { FocusRequester() }
    var text by remember { mutableStateOf(initialQuery.take(240)) }
    var targetBot by remember { mutableStateOf(bot.id) }
    var thisSession by remember { mutableStateOf(!bookmarks) }
    var allRoles by remember { mutableStateOf(bookmarks) }
    var from by remember { mutableStateOf("") }
    var to by remember { mutableStateOf("") }
    var expanded by remember { mutableStateOf(false) }
    var datesVisible by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf<ChatSearchFilter?>(null) }
    var hits by remember { mutableStateOf(emptyList<ChatSearchHit>()) }
    var cursor by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var work by remember { mutableStateOf<Job?>(null) }
    fun cancel() {
        work?.cancel()
        busy = false
    }
    fun clear() {
        cancel()
        filter = null
        hits = emptyList()
        cursor = null
        error = null
    }
    fun close() {
        cancel()
        keyboard?.hide()
        onClose()
    }
    fun run(action: suspend () -> Unit) {
        cancel()
        error = null
        busy = true
        keyboard?.hide()
        focus.clearFocus()
        work = scope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: ChatException) {
                ensureActive()
                if (!isCurrent()) return@launch
                if (e.statusCode == 401) onUnauthorized()
                else error = if (e.code == "http_error" && e.statusCode in setOf(404, 405, 501)) {
                    "当前服务版本无法打开原消息，请升级服务端。"
                } else e.message
            } finally {
                if (coroutineContext[Job]?.isActive == true) busy = false
            }
        }
    }
    fun fetch(next: String? = null) {
        val request = if (next != null) filter ?: return else {
            try {
                val base = if (bookmarks && text.isBlank()) ChatSearchFilter("", targetBot, sessionId.takeIf { thisSession })
                    else historySearchFilter(text, targetBot, sessionId.takeIf { thisSession }, from, to, ZoneId.systemDefault())
                base.copy(allRoles = allRoles, sessionId = base.sessionId.takeUnless { allRoles }, bookmarked = bookmarks)
            } catch (_: RuntimeException) {
                error = "请输入 1 至 120 个字符，并检查日期格式与范围。"
                return
            }.also { clear() }
        }
        run {
            val page = client.searchHistory(token, request, next)
            currentCoroutineContext().ensureActive()
            if (!isCurrent()) return@run
            hits = (hits + page.hits).distinctBy { Triple(it.botId, it.sessionId, it.messageId) }
            cursor = page.nextCursor
            filter = request
        }
    }
    Dialog(
        onDismissRequest = ::close,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Surface(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
            LaunchedEffect(Unit) { fieldFocus.requestFocus() }
            LazyColumn(
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item {
                    SettingsPageHeader(if (bookmarks) "消息收藏夹" else "全历史搜索", onBack = ::close)
                    OutlinedTextField(
                        text, { text = it.take(240); clear() },
                        modifier = Modifier.fillMaxWidth().focusRequester(fieldFocus),
                        label = { Text("搜索词") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { fetch() }),
                    )
                    Box {
                        TextButton(onClick = { expanded = true }) {
                            Text("角色 · " + if (allRoles) "所有角色" else (bots.firstOrNull { it.id == targetBot }?.name ?: bot.name))
                        }
                        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                            DropdownMenuItem(text = { Text("所有角色") }, onClick = {
                                allRoles = true
                                thisSession = false
                                expanded = false
                                clear()
                            })
                            bots.forEach { choice ->
                                DropdownMenuItem(text = { Text(choice.name) }, onClick = {
                                    expanded = false
                                    allRoles = false
                                    targetBot = choice.id
                                    thisSession = thisSession && targetBot == bot.id
                                    clear()
                                })
                            }
                        }
                    }
                    if (!allRoles && targetBot == bot.id) Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Text("仅当前会话", Modifier.weight(1f))
                        Switch(thisSession, { thisSession = it; clear() })
                    } else if (!allRoles) Text("搜索所选角色的所有会话")
                    TextButton(onClick = { datesVisible = !datesVisible }) {
                        Text(if (datesVisible) "收起时间范围" else "时间范围")
                    }
                    if (datesVisible) {
                        OutlinedTextField(from, { from = it.take(10); clear() }, Modifier.fillMaxWidth(),
                            label = { Text("开始日期（含，YYYY-MM-DD）") }, singleLine = true)
                        OutlinedTextField(to, { to = it.take(10); clear() }, Modifier.fillMaxWidth(),
                            label = { Text("结束日期（不含，YYYY-MM-DD）") }, singleLine = true)
                    }
                    if (busy) OutlinedButton(onClick = ::cancel) { Text("取消请求") }
                    else Button(onClick = { fetch() }, enabled = bookmarks || text.isNotBlank()) { Text(if (bookmarks) "查看收藏" else "搜索") }
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (filter != null && hits.isEmpty()) Text("没有匹配的历史消息")
                }
                items(hits, key = { it.botId + "/" + it.sessionId + "/" + it.messageId }) { hit ->
                    val matchedFilter = filter
                    Column(Modifier.fillMaxWidth().clickable(enabled = !busy && matchedFilter != null) {
                        if (matchedFilter != null) run {
                            val original = try {
                                client.getMessage(token, hit.messageId, hit.botId.ifEmpty { matchedFilter.botId }, hit.sessionId)
                            } catch (e: ChatException) {
                                if (e.code == "message_not_found" || e.code == "session_not_found" || e.code == "bot_not_found") {
                                    currentCoroutineContext().ensureActive()
                                    if (isCurrent() && filter == matchedFilter) {
                                        hits = hits - hit
                                        error = "原消息或会话已不可用，请重新搜索。"
                                    }
                                    return@run
                                }
                                throw e
                            }
                            currentCoroutineContext().ensureActive()
                            if (!isCurrent() || filter != matchedFilter) return@run
                            if (matchesFreshHistoryHit(original, hit, matchedFilter)) {
                                keyboard?.hide()
                                onLocate(original)
                            } else {
                                hits = hits - hit
                                error = "原消息已发生变化，请重新搜索。"
                            }
                        }
                    }.padding(vertical = 8.dp)) {
                        val role = hit.botId.ifEmpty { matchedFilter?.botId ?: targetBot }
                        val label = bots.firstOrNull { it.id == role }?.name ?: role
                        Text(label + " / " + sessionTitle(role, hit.sessionId), style = MaterialTheme.typography.labelLarge)
                        Text(hit.excerpt)
                        Text((if (hit.match == "reply") "回复" else "正文") + " · " + hit.createdAt,
                            style = MaterialTheme.typography.bodySmall)
                    }
                    HorizontalDivider()
                }
                cursor?.let { next ->
                    item { TextButton(onClick = { fetch(next) }, enabled = !busy) { Text("加载更多结果") } }
                }
            }
        }
    }
}

@Composable
internal fun FocusedHistoryMessage(
    message: ChatMessage, sessionTitle: String, onClose: () -> Unit, onScrollToMessage: (() -> Unit)?,
) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(sessionTitle) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(message.createdAt, style = MaterialTheme.typography.labelMedium)
                Text(message.content)
                if (message.reply.isNotEmpty()) {
                    HorizontalDivider()
                    Text(message.reply)
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("关闭") } },
        dismissButton = onScrollToMessage?.let { jump -> { TextButton(onClick = jump) { Text("在列表中定位") } } },
    )
}

internal fun fallbackHistorySessionTitle(sessionId: String): String =
    if (sessionId == DEFAULT_SESSION_ID) "默认对话" else "会话 $sessionId"
