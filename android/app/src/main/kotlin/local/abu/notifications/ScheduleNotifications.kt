package local.abu.notifications

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import local.abu.BuildConfig
import local.abu.MainActivity
import local.abu.R
import local.abu.data.GroupItem
import local.abu.data.TaskEvent
import local.abu.data.TaskEventPage
import local.abu.data.TaskException
import local.abu.data.TaskScheduleClient
import local.abu.data.normalizeServerBaseUrl
import local.abu.platform.createHealthHttpClient
import local.abu.ui.model.AndroidConnectionStorage
import local.abu.ui.model.AuthMode
import local.abu.ui.model.ConnectionStorage
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

internal const val TASK_EVENTS_CHANNEL_ID = "abu_task_events"
internal const val TASK_EVENTS_CHANNEL_NAME = "阿布任务与提醒"
internal const val TASK_EVENTS_WORK_TAG = "abu_task_events_sync"
internal const val WORK_DATA_OWNER_KEY = "owner_key"

private const val EXTRA_GROUP_ID = "abu_group_id"
private const val EXTRA_GROUP_NOTICE_SEQ = "abu_group_notice_seq"
private const val EXTRA_GROUP_NOTICE_MENTION = "abu_group_notice_mention"
private const val EXTRA_GROUP_NOTICE_THROUGH = "abu_group_notice_through"
private const val NAV_TARGET_GROUP = "group"
internal const val EXTRA_NAV_TARGET = "abu_nav_target"
internal const val EXTRA_OWNER_KEY = "abu_owner_key"
internal const val EXTRA_BOT_ID = "abu_bot_id"
internal const val EXTRA_FOCUS_KIND = "abu_focus_kind"
internal const val EXTRA_PLAN_ID = "abu_plan_id"
internal const val EXTRA_TASK_ID = "abu_task_id"

private const val NAV_TARGET_TASKS = "tasks"
private const val MAX_INDIVIDUAL_NOTIFICATIONS = 3
private const val MAX_PAGES_PER_SYNC = 4
private const val PAGE_LIMIT = 50
private val SafeOwnerKeyPattern = Regex("[0-9a-f]{64}")
private val SafeEntityIdPattern = Regex("[A-Za-z0-9_-]{1,128}")

internal fun notificationOwnerKey(serverUrl: String, username: String): String {
    val canonical = (normalizeServerBaseUrl(serverUrl, allowCleartext = true) ?: serverUrl.trim()).lowercase()
    val material = "$canonical\u0000account:${username.trim().lowercase()}"
    return sha256Hex(material)
}

internal fun uniquePeriodicWorkName(ownerKey: String): String = "abu_task_events_$ownerKey"

internal fun stableEventNotificationId(ownerKey: String, eventId: String): Int =
    stablePositiveInt("$ownerKey\u0000event\u0000$eventId")

internal fun stableSummaryNotificationId(ownerKey: String): Int =
    stablePositiveInt("$ownerKey\u0000summary")

private fun stablePositiveInt(seed: String): Int {
    val digest = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.UTF_8))
    val raw = ((digest[0].toInt() and 0x7f) shl 24) or
        ((digest[1].toInt() and 0xff) shl 16) or
        ((digest[2].toInt() and 0xff) shl 8) or
        (digest[3].toInt() and 0xff)
    return if (raw == 0) 1 else raw
}

private fun sha256Hex(value: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

/**
 * Builds the real WorkManager PeriodicWorkRequest for system-supervised background event polling.
 * Uses connected network constraint and stores ONLY the hashed `ownerKey` (never token/URL/username).
 */
internal fun buildTaskEventsWorkRequest(ownerKey: String): PeriodicWorkRequest {
    require(SafeOwnerKeyPattern.matches(ownerKey)) { "Invalid notification owner key" }
    val constraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .build()
    return PeriodicWorkRequestBuilder<TaskEventsWorker>(15, TimeUnit.MINUTES)
        .setConstraints(constraints)
        .addTag(TASK_EVENTS_WORK_TAG)
        .setInputData(workDataOf(WORK_DATA_OWNER_KEY to ownerKey))
        .build()
}

internal data class NotificationRoute(
    val ownerKey: String,
    val botId: String? = null,
    val focusKind: String? = null,
    val planId: String? = null,
    val taskId: String? = null,
    val groupId: String? = null,
)

internal data class NotificationPayload(
    val id: Int,
    val tag: String,
    val title: String,
    val text: String,
    val route: NotificationRoute,
    val groupNotice: GroupNoticeDelivery? = null,
)

/**
 * Produces strictly privacy-safe notification text: never includes reminder content, task prompt,
 * task output, username, server address, or credentials.
 */
internal fun buildPrivacySafeNotification(ownerKey: String, event: TaskEvent): NotificationPayload {
    val (title, text) = when (event.kind) {
        "reminder" -> "阿布定时提醒" to "有一条定时提醒已到达，点击打开任务页查看"
        "task" -> when (event.status) {
            "completed" -> "阿布任务已完成" to "有一条后台任务已完成，点击查看结果"
            "failed" -> "阿布任务执行失败" to "有一条后台任务未能完成，点击查看详情"
            "interrupted" -> "阿布任务已中断" to "有一条后台任务在运行中中断，点击查看"
            "cancelled" -> "阿布任务已取消" to "有一条后台任务已取消，点击查看"
            else -> "阿布任务动态" to "有一条后台任务状态已更新，点击查看"
        }
        "plan" -> when (event.status) {
            "missed" -> "阿布定时计划已错过" to "有一条定时计划未能按时触发，点击查看"
            "model_not_configured" -> "阿布定时计划未执行" to "后台未配置模型，点击查看计划状态"
            "task_limit" -> "阿布定时计划未执行" to "任务队列已达上限，点击查看计划状态"
            "id_conflict" -> "阿布定时计划未执行" to "定时计划未能入队，点击查看计划状态"
            else -> "阿布定时计划动态" to "有一条定时计划状态已更新，点击查看"
        }
        else -> "阿布任务与提醒动态" to "有新的任务或计划动态，点击查看"
    }
    return NotificationPayload(
        id = stableEventNotificationId(ownerKey, event.id),
        tag = ownerKey,
        title = title,
        text = text,
        route = NotificationRoute(
            ownerKey = ownerKey,
            botId = event.botId.takeIf { SafeEntityIdPattern.matches(it) },
            focusKind = event.kind,
            planId = event.planId?.takeIf { SafeEntityIdPattern.matches(it) },
            taskId = event.taskId?.takeIf { SafeEntityIdPattern.matches(it) },
        ),
    )
}

internal fun buildPrivacySafeSummaryNotification(
    ownerKey: String,
    count: Int,
    hasMore: Boolean,
): NotificationPayload {
    val countText = if (hasMore) "$count+" else "$count"
    return NotificationPayload(
        id = stableSummaryNotificationId(ownerKey),
        tag = ownerKey,
        title = "阿布有新的任务与提醒动态",
        text = "收到 $countText 条新动态，点击打开任务页查看",
        route = NotificationRoute(ownerKey = ownerKey),
    )
}

internal fun parseNotificationRoute(intent: Intent?): NotificationRoute? {
    if (intent == null) return null
    val target = intent.getStringExtra(EXTRA_NAV_TARGET)
    if (target != NAV_TARGET_TASKS && target != NAV_TARGET_GROUP) return null
    val ownerKey = intent.getStringExtra(EXTRA_OWNER_KEY) ?: return null
    if (!SafeOwnerKeyPattern.matches(ownerKey)) return null
    if (target == NAV_TARGET_GROUP) {
        val group = intent.getStringExtra(EXTRA_GROUP_ID)?.takeIf { SafeEntityIdPattern.matches(it) } ?: return null
        return NotificationRoute(ownerKey, groupId = group)
    }
    return NotificationRoute(
        ownerKey = ownerKey,
        botId = intent.getStringExtra(EXTRA_BOT_ID)?.takeIf { SafeEntityIdPattern.matches(it) },
        focusKind = intent.getStringExtra(EXTRA_FOCUS_KIND)?.takeIf { it in setOf("reminder", "plan", "task") },
        planId = intent.getStringExtra(EXTRA_PLAN_ID)?.takeIf { SafeEntityIdPattern.matches(it) },
        taskId = intent.getStringExtra(EXTRA_TASK_ID)?.takeIf { SafeEntityIdPattern.matches(it) },
    )
}

internal data class OwnerNotificationRecord(
    val enabled: Boolean = false,
    val cursor: String? = null,
    val lastSyncAtEpochMs: Long? = null,
    val lastSyncError: String? = null,
    val postedNotificationIds: Set<Int> = emptySet(),
    val epoch: Long = 0L,
)

internal interface ScheduleNotificationStore {
    fun load(ownerKey: String): OwnerNotificationRecord
    fun save(ownerKey: String, record: OwnerNotificationRecord)
    fun clearOwner(ownerKey: String)
    var activeOwnerKey: String?
}

internal class InMemoryScheduleNotificationStore : ScheduleNotificationStore {
    private val map = mutableMapOf<String, OwnerNotificationRecord>()
    override var activeOwnerKey: String? = null

    override fun load(ownerKey: String): OwnerNotificationRecord = map[ownerKey] ?: OwnerNotificationRecord()

    override fun save(ownerKey: String, record: OwnerNotificationRecord) {
        map[ownerKey] = record
    }

    override fun clearOwner(ownerKey: String) {
        map.remove(ownerKey)
        if (activeOwnerKey == ownerKey) activeOwnerKey = null
    }
}

internal class SharedPrefsScheduleNotificationStore(context: Context) : ScheduleNotificationStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override var activeOwnerKey: String?
        get() = prefs.getString(KEY_ACTIVE_OWNER, null)?.takeIf { SafeOwnerKeyPattern.matches(it) }
        set(value) {
            val editor = prefs.edit()
            if (value == null) editor.remove(KEY_ACTIVE_OWNER) else editor.putString(KEY_ACTIVE_OWNER, value)
            editor.apply()
        }

    override fun load(ownerKey: String): OwnerNotificationRecord {
        val enabled = prefs.getBoolean(key(ownerKey, "enabled"), false)
        val cursor = prefs.getString(key(ownerKey, "cursor"), null)?.takeIf { it.toLongOrNull()?.let { n -> n >= 0 } == true }
        val lastSyncRaw = prefs.getLong(key(ownerKey, "last_sync"), -1L)
        val lastSync = lastSyncRaw.takeIf { it > 0L }
        val lastError = prefs.getString(key(ownerKey, "last_error"), null)?.takeIf { it.isNotBlank() }
        val ids = prefs.getStringSet(key(ownerKey, "ids"), emptySet())
            .orEmpty()
            .mapNotNull { it.toIntOrNull() }
            .toSet()
        val epoch = prefs.getLong(key(ownerKey, "epoch"), 0L).coerceAtLeast(0L)
        return OwnerNotificationRecord(
            enabled = enabled,
            cursor = cursor,
            lastSyncAtEpochMs = lastSync,
            lastSyncError = lastError,
            postedNotificationIds = ids,
            epoch = epoch,
        )
    }

    override fun save(ownerKey: String, record: OwnerNotificationRecord) {
        val editor = prefs.edit()
            .putBoolean(key(ownerKey, "enabled"), record.enabled)
            .putLong(key(ownerKey, "epoch"), record.epoch)
        if (record.cursor != null) editor.putString(key(ownerKey, "cursor"), record.cursor)
        else editor.remove(key(ownerKey, "cursor"))
        if (record.lastSyncAtEpochMs != null) editor.putLong(key(ownerKey, "last_sync"), record.lastSyncAtEpochMs)
        else editor.remove(key(ownerKey, "last_sync"))
        if (record.lastSyncError != null) editor.putString(key(ownerKey, "last_error"), record.lastSyncError)
        else editor.remove(key(ownerKey, "last_error"))
        editor.putStringSet(key(ownerKey, "ids"), record.postedNotificationIds.map { it.toString() }.toSet())
        editor.apply()
    }

    override fun clearOwner(ownerKey: String) {
        val editor = prefs.edit()
            .remove(key(ownerKey, "enabled"))
            .remove(key(ownerKey, "cursor"))
            .remove(key(ownerKey, "last_sync"))
            .remove(key(ownerKey, "last_error"))
            .remove(key(ownerKey, "ids"))
            .remove(key(ownerKey, "epoch"))
        if (activeOwnerKey == ownerKey) editor.remove(KEY_ACTIVE_OWNER)
        editor.apply()
    }

    private fun key(ownerKey: String, field: String) = "o_${ownerKey}_$field"

    private companion object {
        const val PREFS_NAME = "abu_schedule_notifications"
        const val KEY_ACTIVE_OWNER = "active_owner"
    }
}

internal interface TaskNotificationDispatcher {
    fun ensureChannel()
    fun canPostNotifications(): Boolean
    fun post(payload: NotificationPayload): Boolean
    fun cancelOwnerNotifications(ownerKey: String, knownIds: Set<Int>)
}

internal class AndroidTaskNotificationDispatcher(context: Context) : TaskNotificationDispatcher {
    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val compat = NotificationManagerCompat.from(appContext)

    override fun ensureChannel() {
        val existing = manager.getNotificationChannel(TASK_EVENTS_CHANNEL_ID)
        if (existing != null) return
        val channel = NotificationChannel(
            TASK_EVENTS_CHANNEL_ID,
            TASK_EVENTS_CHANNEL_NAME,
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "家庭账号群聊、定时提醒与后台任务状态"
        }
        manager.createNotificationChannel(channel)
    }

    override fun canPostNotifications(): Boolean {
        if (Build.VERSION.SDK_INT >= 33) {
            val granted = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return false
        }
        if (!compat.areNotificationsEnabled()) return false
        val channel = manager.getNotificationChannel(TASK_EVENTS_CHANNEL_ID)
        if (channel != null && channel.importance == NotificationManager.IMPORTANCE_NONE) return false
        return true
    }

    override fun post(payload: NotificationPayload): Boolean {
        ensureChannel()
        if (!canPostNotifications()) return false
        val intent = Intent(appContext, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_NAV_TARGET, if (payload.route.groupId == null) NAV_TARGET_TASKS else NAV_TARGET_GROUP)
            payload.route.groupId?.let { putExtra(EXTRA_GROUP_ID, it) }
            putExtra(EXTRA_OWNER_KEY, payload.route.ownerKey)
            payload.route.botId?.let { putExtra(EXTRA_BOT_ID, it) }
            payload.route.focusKind?.let { putExtra(EXTRA_FOCUS_KIND, it) }
            payload.route.planId?.let { putExtra(EXTRA_PLAN_ID, it) }
            payload.route.taskId?.let { putExtra(EXTRA_TASK_ID, it) }
        }
        val pendingIntent = PendingIntent.getActivity(
            appContext,
            payload.id,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(appContext, TASK_EVENTS_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tab_tasks)
            .setContentTitle(payload.title)
            .setContentText(payload.text)
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(pendingIntent)
            .apply {
                payload.groupNotice?.let { notice ->
                    addExtras(Bundle().apply {
                        putString(EXTRA_GROUP_ID, payload.route.groupId)
                        putLong(EXTRA_GROUP_NOTICE_SEQ, notice.seq)
                        putBoolean(EXTRA_GROUP_NOTICE_MENTION, notice.mention)
                        putLong(EXTRA_GROUP_NOTICE_THROUGH, notice.through)
                    })
                }
            }
            .build()
        return try {
            compat.notify(payload.tag, payload.id, notification)
            true
        } catch (_: SecurityException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    internal fun activeGroupNoticeDeliveries(ownerKey: String, knownGroups: Set<String>): Map<String, GroupNoticeDelivery?> {
        val legacyIds = knownGroups.associateBy { groupNotificationId(ownerKey, it) }
        return runCatching {
            manager.activeNotifications.filter { it.tag == ownerKey }.mapNotNull { notification ->
                val extras = notification.notification.extras
                val group = extras.getString(EXTRA_GROUP_ID) ?: legacyIds[notification.id] ?: return@mapNotNull null
                val seq = extras.getLong(EXTRA_GROUP_NOTICE_SEQ)
                group to if (seq > 0) GroupNoticeDelivery(seq, extras.getBoolean(EXTRA_GROUP_NOTICE_MENTION),
                    extras.getLong(EXTRA_GROUP_NOTICE_THROUGH, seq)) else null
            }.toMap()
        }.getOrDefault(emptyMap())
    }

    internal fun cancelGroupNotification(ownerKey: String, groupId: String) =
        compat.cancel(ownerKey, groupNotificationId(ownerKey, groupId))

    override fun cancelOwnerNotifications(ownerKey: String, knownIds: Set<Int>) {
        val notices = appContext.getSharedPreferences("abu_group_notices", Context.MODE_PRIVATE)
        val edit = notices.edit()
        notices.all.keys.filter { it.startsWith("$ownerKey:") }.forEach { edit.remove(it) }
        edit.apply()
        knownIds.forEach { id ->
            runCatching { compat.cancel(ownerKey, id) }
        }
        runCatching {
            manager.activeNotifications
                .filter { it.tag == ownerKey }
                .forEach { manager.cancel(ownerKey, it.id) }
        }
    }
}

internal interface ScheduleWorkScheduler {
    fun schedulePeriodic(ownerKey: String, replaceExisting: Boolean)
    fun cancelOwner(ownerKey: String)
    fun cancelAll()
}

internal class WorkManagerScheduleWorkScheduler(context: Context) : ScheduleWorkScheduler {
    private val appContext = context.applicationContext

    override fun schedulePeriodic(ownerKey: String, replaceExisting: Boolean) {
        val request = buildTaskEventsWorkRequest(ownerKey)
        val policy = if (replaceExisting) {
            ExistingPeriodicWorkPolicy.UPDATE
        } else {
            ExistingPeriodicWorkPolicy.KEEP
        }
        WorkManager.getInstance(appContext).enqueueUniquePeriodicWork(
            uniquePeriodicWorkName(ownerKey),
            policy,
            request,
        )
    }

    override fun cancelOwner(ownerKey: String) {
        WorkManager.getInstance(appContext).cancelUniqueWork(uniquePeriodicWorkName(ownerKey))
    }

    override fun cancelAll() {
        WorkManager.getInstance(appContext).cancelAllWorkByTag(TASK_EVENTS_WORK_TAG)
    }
}

internal enum class SyncOutcome {
    Success,
    Retry,
    Stopped,
    PermissionBlocked,
    Unauthorized,
    Failed,
}

internal class NotificationSyncGate {
    private val lock = Any()
    private var currentEpoch = 0L

    fun epoch(): Long = synchronized(lock) { currentEpoch }

    fun <T> withLock(block: () -> T): T = synchronized(lock) { block() }

    fun <T> transition(block: () -> T): T = synchronized(lock) {
        currentEpoch++
        block()
    }
}

internal object ProcessNotificationSyncGate {
    val shared = NotificationSyncGate()
}

/**
 * Bounded background sync engine executed by `TaskEventsWorker`.
 * Reads credentials strictly from encrypted `ConnectionStorage`, verifies the active identity
 * matches `expectedOwnerKey`, polls `GET /api/task-events` by cursor only, collapses event bursts
 * into a single summary notification, and commits cursors only after notification display succeeds.
 */
internal class TaskEventSyncEngine(
    private val connectionStorage: ConnectionStorage,
    private val allowCleartext: Boolean,
    private val store: ScheduleNotificationStore,
    private val dispatcher: TaskNotificationDispatcher,
    private val scheduler: ScheduleWorkScheduler,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val syncGate: NotificationSyncGate = ProcessNotificationSyncGate.shared,
    private val clientFactory: (baseUrl: String) -> TaskScheduleClient,
) {
    private data class ActiveSnapshot(
        val gateEpoch: Long,
        val ownerEpoch: Long,
        val serverUrl: String,
        val token: String,
        val startCursor: String,
    )

    suspend fun syncOnce(expectedOwnerKey: String): SyncOutcome {
        if (!SafeOwnerKeyPattern.matches(expectedOwnerKey)) return SyncOutcome.Stopped

        // Phase 1: Synchronously verify active identity, enabled flag, cursor, and permission BEFORE HTTP.
        val preflight = syncGate.withLock {
            val stored = runCatching { connectionStorage.load() }.getOrNull()
            val storedUrl = stored?.serverUrl?.let { normalizeServerBaseUrl(it, allowCleartext) }
            if (stored == null ||
                stored.authMode != AuthMode.ACCOUNT ||
                stored.token.isBlank() ||
                stored.username.isBlank() ||
                storedUrl == null
            ) {
                stopAndClearStaleOwnerLocked(expectedOwnerKey)
                return@withLock null to SyncOutcome.Stopped
            }

            val actualOwnerKey = notificationOwnerKey(storedUrl, stored.username)
            if (actualOwnerKey != expectedOwnerKey) {
                stopAndClearStaleOwnerLocked(expectedOwnerKey)
                return@withLock null to SyncOutcome.Stopped
            }

            val activeKey = store.activeOwnerKey
            if (activeKey != null && activeKey != expectedOwnerKey) {
                stopAndClearStaleOwnerLocked(expectedOwnerKey)
                return@withLock null to SyncOutcome.Stopped
            }

            val record = store.load(actualOwnerKey)
            val startCursor = record.cursor
            if (!record.enabled || startCursor.isNullOrBlank()) {
                scheduler.cancelOwner(actualOwnerKey)
                return@withLock null to SyncOutcome.Stopped
            }

            if (!dispatcher.canPostNotifications()) {
                store.save(
                    actualOwnerKey,
                    record.copy(lastSyncError = "系统通知权限或通知通道已关闭，暂无法展示新通知。"),
                )
                return@withLock null to SyncOutcome.PermissionBlocked
            }

            ActiveSnapshot(
                gateEpoch = syncGate.epoch(),
                ownerEpoch = record.epoch,
                serverUrl = storedUrl,
                token = stored.token,
                startCursor = startCursor,
            ) to null
        }

        val snap = preflight.first ?: return requireNotNull(preflight.second)
        val client = clientFactory(snap.serverUrl)

        // Phase 2: Perform HTTP I/O strictly WITHOUT holding syncGate lock.
        return try {
            val firstPage = client.events(snap.token, after = snap.startCursor, limit = PAGE_LIMIT)

            if (firstPage.events.isEmpty()) {
                return syncGate.withLock {
                    val live = verifyStillActiveLocked(expectedOwnerKey, snap, snap.startCursor)
                        ?: return@withLock SyncOutcome.Stopped
                    store.save(
                        expectedOwnerKey,
                        live.copy(
                            cursor = firstPage.nextCursor,
                            lastSyncAtEpochMs = nowMs(),
                            lastSyncError = null,
                        ),
                    )
                    SyncOutcome.Success
                }
            }

            if (firstPage.events.size <= MAX_INDIVIDUAL_NOTIFICATIONS && !firstPage.hasMore) {
                var committedCursor = snap.startCursor
                for (event in firstPage.events) {
                    val payload = buildPrivacySafeNotification(expectedOwnerKey, event)
                    val stepOutcome = syncGate.withLock {
                        val live = verifyStillActiveLocked(expectedOwnerKey, snap, committedCursor)
                            ?: return@withLock SyncOutcome.Stopped
                        if (!dispatcher.canPostNotifications()) {
                            store.save(
                                expectedOwnerKey,
                                live.copy(lastSyncError = "系统通知权限或通知通道已关闭，暂无法展示新通知。"),
                            )
                            return@withLock SyncOutcome.PermissionBlocked
                        }
                        if (!dispatcher.post(payload)) {
                            store.save(
                                expectedOwnerKey,
                                live.copy(
                                    cursor = committedCursor,
                                    lastSyncError = "系统通知发送失败，稍后将从断点续处理。",
                                ),
                            )
                            return@withLock SyncOutcome.Retry
                        }
                        val nextIds = live.postedNotificationIds + payload.id
                        committedCursor = event.cursor
                        store.save(
                            expectedOwnerKey,
                            live.copy(
                                cursor = committedCursor,
                                lastSyncAtEpochMs = nowMs(),
                                lastSyncError = null,
                                postedNotificationIds = nextIds,
                            ),
                        )
                        null
                    }
                    if (stepOutcome != null) return stepOutcome
                }
                SyncOutcome.Success
            } else {
                // Backlog / storm protection: drain bounded pages (re-verifying between pages without holding lock across HTTP).
                var totalCount = firstPage.events.size
                var latestCursor = firstPage.nextCursor
                var hasMore = firstPage.hasMore
                var pages = 1
                while (hasMore && pages < MAX_PAGES_PER_SYNC) {
                    val stillValid = syncGate.withLock {
                        verifyStillActiveLocked(expectedOwnerKey, snap, snap.startCursor) != null
                    }
                    if (!stillValid) return SyncOutcome.Stopped
                    val nextPage = client.events(snap.token, after = latestCursor, limit = PAGE_LIMIT)
                    if (nextPage.events.isEmpty()) {
                        hasMore = false
                        break
                    }
                    totalCount += nextPage.events.size
                    latestCursor = nextPage.nextCursor
                    hasMore = nextPage.hasMore
                    pages++
                }
                val summary = buildPrivacySafeSummaryNotification(expectedOwnerKey, totalCount, hasMore)
                syncGate.withLock {
                    val live = verifyStillActiveLocked(expectedOwnerKey, snap, snap.startCursor)
                        ?: return@withLock SyncOutcome.Stopped
                    if (!dispatcher.canPostNotifications()) {
                        store.save(
                            expectedOwnerKey,
                            live.copy(lastSyncError = "系统通知权限或通知通道已关闭，暂无法展示新通知。"),
                        )
                        return@withLock SyncOutcome.PermissionBlocked
                    }
                    if (!dispatcher.post(summary)) {
                        store.save(
                            expectedOwnerKey,
                            live.copy(lastSyncError = "系统通知发送失败，稍后将从断点续处理。"),
                        )
                        return@withLock SyncOutcome.Retry
                    }
                    val nextIds = live.postedNotificationIds + summary.id
                    store.save(
                        expectedOwnerKey,
                        live.copy(
                            cursor = latestCursor,
                            lastSyncAtEpochMs = nowMs(),
                            lastSyncError = null,
                            postedNotificationIds = nextIds,
                        ),
                    )
                    SyncOutcome.Success
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: TaskException) {
            val unauthorized = failure.code == "unauthorized" || failure.statusCode == 401
            syncGate.withLock {
                val live = verifyStillActiveLocked(expectedOwnerKey, snap, snap.startCursor)
                    ?: return@withLock SyncOutcome.Stopped
                when {
                    unauthorized -> {
                        scheduler.cancelOwner(expectedOwnerKey)
                        store.save(
                            expectedOwnerKey,
                            live.copy(lastSyncError = "登录已失效，请重新登录后再启用系统通知。"),
                        )
                        SyncOutcome.Unauthorized
                    }
                    failure.code == "invalid_cursor" -> {
                        store.save(
                            expectedOwnerKey,
                            live.copy(lastSyncError = "通知游标已失效，请关闭后重新开启通知以重建起点。"),
                        )
                        SyncOutcome.Failed
                    }
                    else -> {
                        store.save(
                            expectedOwnerKey,
                            live.copy(lastSyncError = "后台拉取通知动态失败，稍后将由系统自动重试。"),
                        )
                        SyncOutcome.Retry
                    }
                }
            }
        } catch (_: Exception) {
            syncGate.withLock {
                val live = verifyStillActiveLocked(expectedOwnerKey, snap, snap.startCursor)
                    ?: return@withLock SyncOutcome.Stopped
                store.save(
                    expectedOwnerKey,
                    live.copy(lastSyncError = "后台网络连接异常，稍后将由系统自动重试。"),
                )
                SyncOutcome.Retry
            }
        }
    }

    /**
     * Re-verifies inside `syncGate` that the exact same server, username, token, owner epoch,
     * gate epoch, enabled toggle, and cursor are still live before ANY notification post, cursor
     * advance, error writeback, or cancellation.
     */
    private fun verifyStillActiveLocked(
        expectedOwnerKey: String,
        snap: ActiveSnapshot,
        expectedCursor: String,
    ): OwnerNotificationRecord? {
        if (syncGate.epoch() != snap.gateEpoch) return null
        val stored = runCatching { connectionStorage.load() }.getOrNull() ?: return null
        val storedUrl = normalizeServerBaseUrl(stored.serverUrl, allowCleartext) ?: return null
        if (stored.authMode != AuthMode.ACCOUNT ||
            stored.token != snap.token ||
            storedUrl != snap.serverUrl ||
            stored.username.isBlank()
        ) {
            return null
        }
        if (notificationOwnerKey(storedUrl, stored.username) != expectedOwnerKey) return null
        val activeKey = store.activeOwnerKey
        if (activeKey != null && activeKey != expectedOwnerKey) return null
        val current = store.load(expectedOwnerKey)
        if (!current.enabled || current.epoch != snap.ownerEpoch || current.cursor != expectedCursor) {
            return null
        }
        return current
    }

    private fun stopAndClearStaleOwnerLocked(ownerKey: String) {
        val known = store.load(ownerKey).postedNotificationIds
        scheduler.cancelOwner(ownerKey)
        dispatcher.cancelOwnerNotifications(ownerKey, known)
    }
}

internal fun groupNotificationId(owner: String, group: String) = stablePositiveInt("group/$owner/$group")

internal data class GroupNoticeDelivery(val seq: Long, val mention: Boolean, val through: Long = seq)

internal fun reconcileGroupNotices(
    owner: String,
    first: Boolean,
    rooms: List<GroupItem>,
    previous: Map<String, Long>,
    active: Map<String, GroupNoticeDelivery?>,
    cancel: (String) -> Unit,
    post: (NotificationPayload) -> Boolean,
): Map<String, Long> {
    val members = rooms.mapTo(mutableSetOf()) { it.id }
    (previous.keys + active.keys).filterNot { it in members }.forEach(cancel)

    return rooms.associate { room ->
        val id = groupNotificationId(owner, room.id)
        val delivered = active[room.id]
        val seen = maxOf(previous[room.id] ?: 0L, delivered?.through ?: 0L)
        val canNotify = !room.muted && room.unread > 0
        // An installed notification remembers the event it describes. The high-water mark only deduplicates new deliveries.
        val stillValid = delivered != null &&
            (if (delivered.mention) room.mention else room.notify) >= delivered.seq
        if (!canNotify || active.containsKey(room.id) && !stillValid) cancel(room.id)

        val newest = maxOf(room.notify, room.mention)
        var nextSeen = maxOf(seen, newest)
        if (!first && canNotify && newest > seen) {
            val mention = room.mention > seen
            val delivery = GroupNoticeDelivery(if (mention) room.mention else room.notify, mention, newest)
            val text = if (mention) "群里有人点名了你" else "群聊有新消息"
            if (!post(NotificationPayload(id, owner, "布灵", text, NotificationRoute(owner, groupId = room.id), delivery))) {
                nextSeen = seen
            }
        }
        room.id to nextSeen
    }
}

private suspend fun syncGroupNotifications(context: Context, owner: String, http: io.ktor.client.HttpClient) {
    val connections = AndroidConnectionStorage(context)
    val store = SharedPrefsScheduleNotificationStore(context)
    val dispatcher = AndroidTaskNotificationDispatcher(context)
    val gate = ProcessNotificationSyncGate.shared
    val prefs = context.getSharedPreferences("abu_group_notices", Context.MODE_PRIVATE)
    val session = gate.withLock {
        val conn = connections.load()
        val epoch = store.load(owner)
        if (conn.authMode != AuthMode.ACCOUNT || conn.token.isBlank() || !epoch.enabled ||
            store.activeOwnerKey != owner || notificationOwnerKey(conn.serverUrl, conn.username) != owner ||
            !dispatcher.canPostNotifications()) null else conn to epoch.epoch
    } ?: return
    val conn = session.first
    val rooms = try {
        local.abu.data.GroupsClient(http, conn.serverUrl, BuildConfig.DEBUG).directory(conn.token).groups
    } catch (e: kotlinx.coroutines.CancellationException) { throw e
    } catch (e: local.abu.data.GroupRequestException) {
        if (e.status !in listOf(401, 404, 405)) return
        emptyList()
    } catch (_: Exception) { return }
    gate.withLock {
        val current = store.load(owner)
        if (store.activeOwnerKey != owner || !current.enabled || current.epoch != session.second ||
            connections.load() != conn) return@withLock
        val slot = "$owner:${current.epoch}:"
        val readyKey = slot + "ready"
        val first = !prefs.getBoolean(readyKey, false)
        val ownerKeys = prefs.all.keys.filter { it.startsWith("$owner:") }
        val groupKeys = ownerKeys.filter { !it.endsWith(":ready") }
        val previous = groupKeys.filter { it.startsWith(slot) }
            .associate { it.removePrefix(slot) to prefs.getLong(it, 0) }
        val knownGroups = groupKeys.mapTo(mutableSetOf()) { it.substringAfterLast(':') }
        rooms.mapTo(knownGroups) { it.id }
        val seen = reconcileGroupNotices(owner, first, rooms, previous,
            dispatcher.activeGroupNoticeDeliveries(owner, knownGroups),
            cancel = { dispatcher.cancelGroupNotification(owner, it) }, post = dispatcher::post)
        val edit = prefs.edit()
        ownerKeys.filter { it != readyKey && (!it.startsWith(slot) || it.removePrefix(slot) !in seen) }.forEach { edit.remove(it) }
        seen.forEach { (id, sequence) -> edit.putLong(slot + id, sequence) }
        edit.putBoolean(slot + "ready", true).apply()
    }
}

/** Real Android WorkManager CoroutineWorker executing bounded cursor-based event notifications. */
internal class TaskEventsWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val expectedOwnerKey = inputData.getString(WORK_DATA_OWNER_KEY) ?: return Result.success()
        val http = createHealthHttpClient()
        return try {
            val engine = TaskEventSyncEngine(
                connectionStorage = AndroidConnectionStorage(applicationContext),
                allowCleartext = BuildConfig.DEBUG,
                store = SharedPrefsScheduleNotificationStore(applicationContext),
                dispatcher = AndroidTaskNotificationDispatcher(applicationContext),
                scheduler = WorkManagerScheduleWorkScheduler(applicationContext),
                clientFactory = { url -> TaskScheduleClient(http) { url } },
            )
            val outcome = engine.syncOnce(expectedOwnerKey)
            syncGroupNotifications(applicationContext, expectedOwnerKey, http)
            when (outcome) {
                SyncOutcome.Retry -> Result.retry()
                SyncOutcome.Success,
                SyncOutcome.Stopped,
                SyncOutcome.PermissionBlocked,
                SyncOutcome.Unauthorized,
                SyncOutcome.Failed,
                -> Result.success()
            }
        } finally {
            http.close()
        }
    }
}

/**
 * UI-facing controller for family-account system notifications toggle, initial `after=latest`
 * cursor bootstrap, permission/system-disabled honest reporting, and identity-switch cleanup.
 */
internal class ScheduleNotificationsController(
    private val store: ScheduleNotificationStore,
    private val dispatcher: TaskNotificationDispatcher,
    private val scheduler: ScheduleWorkScheduler,
    private val fetchEvents: suspend (token: String, after: String, limit: Int) -> TaskEventPage,
    private val syncGate: NotificationSyncGate = ProcessNotificationSyncGate.shared,
    private val onUnauthorized: (String) -> Unit = {},
) {
    private var activeServerUrl = ""
    private var activeUsername = ""
    private var activeToken = ""
    private var activeAuthMode by mutableStateOf(AuthMode.NONE)
    private var activeOwner: String? = null
    private var generation = 0L

    var enabled by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set
    var systemAllowed by mutableStateOf(true)
        private set
    var cursor by mutableStateOf<String?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var statusNotice by mutableStateOf<String?>(null)
        private set

    val familyAccountEnabled: Boolean
        get() = activeAuthMode == AuthMode.ACCOUNT &&
            activeToken.isNotBlank() &&
            activeUsername.isNotBlank() &&
            activeServerUrl.isNotBlank() &&
            activeOwner != null

    fun bindSession(serverUrl: String, username: String, token: String, authMode: AuthMode) {
        val validAccount = authMode == AuthMode.ACCOUNT &&
            serverUrl.isNotBlank() &&
            username.isNotBlank() &&
            token.isNotBlank()
        if (!validAccount) {
            syncGate.transition {
                generation++
                val previousOwner = store.activeOwnerKey
                if (previousOwner != null) {
                    cancelWorkAndNotificationsLocked(previousOwner)
                    store.activeOwnerKey = null
                }
                scheduler.cancelAll()
                activeServerUrl = ""
                activeUsername = ""
                activeToken = ""
                activeAuthMode = AuthMode.NONE
                activeOwner = null
                enabled = false
                busy = false
                cursor = null
                error = null
                statusNotice = null
            }
            return
        }

        val nextOwner = notificationOwnerKey(serverUrl, username)
        syncGate.transition {
            val previousOwner = store.activeOwnerKey
            if (previousOwner != null && previousOwner != nextOwner) {
                cancelWorkAndNotificationsLocked(previousOwner)
            }
            val changed = activeOwner != nextOwner || activeToken != token
            if (changed) {
                generation++
                val existing = store.load(nextOwner)
                if (existing.enabled || existing.cursor != null) {
                    store.save(nextOwner, existing.copy(epoch = existing.epoch + 1))
                }
            }
            activeServerUrl = serverUrl
            activeUsername = username
            activeToken = token
            activeAuthMode = AuthMode.ACCOUNT
            activeOwner = nextOwner
            store.activeOwnerKey = nextOwner
        }
        refreshLocalStatus(reconcileSchedule = true)
    }

    fun refreshLocalStatus(reconcileSchedule: Boolean = false) {
        val owner = activeOwner ?: return
        val record = syncGate.withLock { store.load(owner) }
        systemAllowed = dispatcher.canPostNotifications()
        enabled = record.enabled && !record.cursor.isNullOrBlank()
        cursor = record.cursor
        error = record.lastSyncError
        if (enabled && !systemAllowed) {
            statusNotice = "系统通知权限或通知通道已关闭，当前不会弹出提醒；请在系统设置中重新开启。"
        } else if (enabled) {
            statusNotice = "已启用系统通知（由系统 WorkManager 联网定期检查，最短约 15 分钟周期；非精确闹钟，不承诺分钟级送达）。"
            if (reconcileSchedule) {
                dispatcher.ensureChannel()
                scheduler.schedulePeriodic(owner, replaceExisting = false)
            }
        } else {
            statusNotice = null
        }
    }

    fun onPermissionDenied() {
        systemAllowed = false
        enabled = false
        error = "系统未授予通知权限，系统通知未启用；可在系统设置中开启通知权限后再试。"
        statusNotice = null
    }

    /**
     * Enables system notifications for the current family account.
     * Bootstraps the cursor via `GET /api/task-events?after=latest` on first enable and persists
     * it BEFORE reporting enabled; re-enabling resumes any existing cursor without skipping events.
     */
    suspend fun enableNotifications(): Boolean {
        if (!familyAccountEnabled || busy) return false
        val owner = activeOwner ?: return false
        dispatcher.ensureChannel()
        if (!dispatcher.canPostNotifications()) {
            systemAllowed = false
            enabled = false
            error = "系统通知权限或「阿布任务与提醒」通知通道被系统禁用，请先在系统设置中开启。"
            statusNotice = null
            return false
        }
        val gen = generation
        val tok = activeToken
        val existingCursor = syncGate.withLock { store.load(owner).cursor }
        busy = true
        error = null
        statusNotice = null
        return try {
            val establishedCursor = existingCursor ?: run {
                val page = fetchEvents(tok, "latest", PAGE_LIMIT)
                if (gen != generation) return false
                page.nextCursor
            }
            val activated = syncGate.transition {
                if (gen != generation || activeOwner != owner || activeToken != tok || !dispatcher.canPostNotifications()) {
                    return@transition false
                }
                val latest = store.load(owner)
                val updated = latest.copy(
                    enabled = true,
                    cursor = latest.cursor ?: establishedCursor,
                    lastSyncError = null,
                    epoch = latest.epoch + 1,
                )
                store.save(owner, updated)
                store.activeOwnerKey = owner
                scheduler.schedulePeriodic(owner, replaceExisting = true)
                systemAllowed = true
                enabled = true
                cursor = updated.cursor
                error = null
                statusNotice = "已启用系统通知（由系统 WorkManager 联网定期检查，最短约 15 分钟周期；非精确闹钟，不承诺分钟级送达）。"
                true
            }
            activated
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: TaskException) {
            val unauthorized = failure.code == "unauthorized" || failure.statusCode == 401
            if (unauthorized && gen == generation) {
                clearCurrentSessionOnExpiry(owner)
                onUnauthorized(tok)
            } else if (gen == generation) {
                enabled = false
                error = "无法建立通知起点，系统通知尚未启用（${failure.code}）。"
            }
            false
        } catch (_: Exception) {
            if (gen == generation) {
                enabled = false
                error = "无法连接服务器建立通知起点，系统通知尚未启用，请检查网络后重试。"
            }
            false
        } finally {
            if (gen == generation) busy = false
        }
    }

    fun disableNotifications() {
        val owner = activeOwner ?: return
        syncGate.transition {
            val existing = store.load(owner)
            store.save(owner, existing.copy(enabled = false, lastSyncError = null, epoch = existing.epoch + 1))
            scheduler.cancelOwner(owner)
            enabled = false
            error = null
            statusNotice = "已关闭系统通知；再次开启时将从上次游标继续，不跳过未读动态。"
        }
    }

    /** Called on logout, account deletion, or recovery switch to cancel work, clear notifications, and wipe cursor. */
    fun clearIdentity(serverUrl: String, username: String) {
        syncGate.transition {
            generation++
            if (serverUrl.isNotBlank() && username.isNotBlank()) {
                val owner = notificationOwnerKey(serverUrl, username)
                cancelWorkAndNotificationsLocked(owner)
                store.clearOwner(owner)
            }
            val current = activeOwner
            if (current != null) {
                cancelWorkAndNotificationsLocked(current)
                store.clearOwner(current)
            }
            store.activeOwnerKey?.let { stale ->
                cancelWorkAndNotificationsLocked(stale)
                store.clearOwner(stale)
            }
            scheduler.cancelAll()
            activeServerUrl = ""
            activeUsername = ""
            activeToken = ""
            activeAuthMode = AuthMode.NONE
            activeOwner = null
            enabled = false
            busy = false
            cursor = null
            error = null
            statusNotice = null
        }
    }

    private fun clearCurrentSessionOnExpiry(owner: String) {
        syncGate.transition {
            generation++
            cancelWorkAndNotificationsLocked(owner)
            store.clearOwner(owner)
            enabled = false
            cursor = null
            error = null
            statusNotice = null
        }
    }

    private fun cancelWorkAndNotificationsLocked(ownerKey: String) {
        val known = store.load(ownerKey).postedNotificationIds
        scheduler.cancelOwner(ownerKey)
        dispatcher.cancelOwnerNotifications(ownerKey, known)
    }
}
