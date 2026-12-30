package local.abu

import androidx.work.NetworkType
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import local.abu.data.GroupItem
import local.abu.data.TaskScheduleClient
import local.abu.notifications.GroupNoticeDelivery
import local.abu.notifications.InMemoryScheduleNotificationStore
import local.abu.notifications.NotificationPayload
import local.abu.notifications.NotificationRoute
import local.abu.notifications.NotificationSyncGate
import local.abu.notifications.ScheduleNotificationsController
import local.abu.notifications.ScheduleWorkScheduler
import local.abu.notifications.SyncOutcome
import local.abu.notifications.TaskEventSyncEngine
import local.abu.notifications.TaskNotificationDispatcher
import local.abu.notifications.WORK_DATA_OWNER_KEY
import local.abu.notifications.buildTaskEventsWorkRequest
import local.abu.notifications.groupNotificationId
import local.abu.notifications.notificationOwnerKey
import local.abu.notifications.reconcileGroupNotices
import local.abu.notifications.stableEventNotificationId
import local.abu.ui.model.AuthMode
import local.abu.ui.model.InMemoryConnectionStorage
import local.abu.ui.model.StoredConnection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ScheduleNotificationsTest {

    private class FakeDispatcher(var allowed: Boolean = true) : TaskNotificationDispatcher {
        var channelEnsured = false
        var failNextPost = false
        val posted = mutableListOf<NotificationPayload>()
        val cancelledOwners = mutableListOf<Pair<String, Set<Int>>>()

        override fun ensureChannel() {
            channelEnsured = true
        }

        override fun canPostNotifications(): Boolean = allowed

        override fun post(payload: NotificationPayload): Boolean {
            if (!allowed) return false
            if (failNextPost) {
                failNextPost = false
                return false
            }
            posted += payload
            return true
        }

        override fun cancelOwnerNotifications(ownerKey: String, knownIds: Set<Int>) {
            cancelledOwners += ownerKey to knownIds
        }
    }

    private class FakeScheduler : ScheduleWorkScheduler {
        val scheduled = mutableListOf<Pair<String, Boolean>>()
        val cancelledOwners = mutableListOf<String>()
        var cancelAllCalls = 0

        override fun schedulePeriodic(ownerKey: String, replaceExisting: Boolean) {
            scheduled += ownerKey to replaceExisting
        }

        override fun cancelOwner(ownerKey: String) {
            cancelledOwners += ownerKey
        }

        override fun cancelAll() {
            cancelAllCalls++
        }
    }

    private class GroupNoticeFixture {
        val owner = notificationOwnerKey("https://home.example.com", "bob")
        val active = mutableMapOf<String, GroupNoticeDelivery?>()
        val posted = mutableListOf<NotificationPayload>()
        val cancelled = mutableListOf<String>()
        var seen = emptyMap<String, Long>()
        var ready = false
        var failPost = false

        fun sync(vararg rooms: GroupItem) {
            seen = reconcileGroupNotices(owner, !ready, rooms.toList(), seen, active.toMap(),
                cancel = { id -> cancelled += id; active.remove(id) },
                post = { payload ->
                    if (failPost) false else {
                        posted += payload
                        val room = requireNotNull(payload.route.groupId)
                        assertEquals(owner, payload.tag)
                        assertEquals(groupNotificationId(owner, room), payload.id)
                        active[room] = payload.groupNotice
                        true
                    }
                })
            ready = true
        }
    }

    private fun room(id: String, notify: Long, mention: Long = 0, unread: Int = 1, muted: Boolean = false) =
        GroupItem(id, "Test room", "alice", "", unread = unread, notify = notify, mention = mention, muted = muted)

    @Test
    fun withdrawnMentionCancelsOnlyItsDeliveredNoticeWithoutReplayingUnread() {
        val fixture = GroupNoticeFixture()
        val other = room("other", 20)
        fixture.sync(room("group", 10), other)
        assertTrue(fixture.posted.isEmpty())

        fixture.sync(room("group", 11, mention = 11, unread = 2), other.copy(notify = 21))
        assertEquals(GroupNoticeDelivery(11, true), fixture.active["group"])
        assertEquals(GroupNoticeDelivery(21, false), fixture.active["other"])
        fixture.sync(room("group", 0), other.copy(notify = 21))
        assertEquals(listOf("group"), fixture.cancelled)
        assertNull(fixture.active["group"])
        assertEquals(GroupNoticeDelivery(21, false), fixture.active["other"])
        assertEquals(11L, fixture.seen["group"])

        fixture.sync(room("group", 10), other.copy(notify = 21))
        assertEquals(2, fixture.posted.size)
        fixture.sync(room("group", 12), other.copy(notify = 21))
        assertEquals(GroupNoticeDelivery(12, false), fixture.active["group"])
    }

    @Test
    fun checksTheDisplayedEventEvenWhenTheDirectoryKeepsAnotherUnreadSequence() {
        val fixture = GroupNoticeFixture()
        fixture.sync(room("group", 10))
        fixture.sync(room("group", 13, mention = 11, unread = 3))
        assertEquals(GroupNoticeDelivery(11, true, through = 13), fixture.active["group"])

        // Notification metadata still deduplicates if the process stopped before persisting its cursor.
        fixture.seen = emptyMap()
        fixture.sync(room("group", 0, mention = 11, unread = 2))
        assertTrue(fixture.cancelled.isEmpty())
        fixture.sync(room("group", 13, unread = 1))
        assertEquals(listOf("group"), fixture.cancelled)
        assertEquals(1, fixture.posted.size)

        fixture.sync(room("group", 14, mention = 11, unread = 2))
        assertEquals(GroupNoticeDelivery(14, false), fixture.active["group"])
        fixture.sync(room("group", 14))
        assertEquals(GroupNoticeDelivery(14, false), fixture.active["group"])
        assertEquals(listOf("group"), fixture.cancelled)
    }

    @Test
    fun hidesLegacyMutedReadAndDepartedRoomNoticesAndDoesNotRetryMutedHistory() {
        val fixture = GroupNoticeFixture()
        fixture.sync(room("legacy", 5), room("muted", 5), room("read", 5))
        fixture.active["legacy"] = null
        fixture.active["departed"] = GroupNoticeDelivery(7, true)
        fixture.sync(room("legacy", 5), room("muted", 6, muted = true), room("read", 0, unread = 0))
        assertEquals(setOf("legacy", "muted", "read", "departed"), fixture.cancelled.toSet())
        assertTrue(fixture.active.isEmpty())
        assertNull(fixture.seen["departed"])
        fixture.sync(room("muted", 6))
        assertTrue(fixture.posted.isEmpty())
        fixture.failPost = true
        fixture.sync(room("muted", 7))
        assertEquals(6L, fixture.seen["muted"])
        fixture.failPost = false
        fixture.sync(room("muted", 7))
        assertEquals(GroupNoticeDelivery(7, false), fixture.active["muted"])
        fixture.sync()
        assertTrue(fixture.seen.isEmpty())
        assertTrue(fixture.active.isEmpty())
    }

    @Test
    fun workRequestEnforcesConnectedNetworkConstraintAndNeverContainsSecrets() {
        val ownerKey = notificationOwnerKey("https://home.example.com", "alice")
        val request = buildTaskEventsWorkRequest(ownerKey)
        assertEquals(NetworkType.CONNECTED, request.workSpec.constraints.requiredNetworkType)
        val inputData = request.workSpec.input
        assertEquals(ownerKey, inputData.getString(WORK_DATA_OWNER_KEY))
        // Must contain ONLY hashed owner key — never token, username, or server URL.
        val dumped = inputData.keyValueMap.toString()
        assertFalse(dumped.contains("alice"))
        assertFalse(dumped.contains("home.example.com"))
        assertFalse(dumped.contains("token", ignoreCase = true))
    }

    @Test
    fun enableBootstrapsAfterLatestBeforeEnablingAndResumesExistingCursorWithoutSkipping() = runTest {
        val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
        val queries = mutableListOf<String>()
        var failLatest = true
        HttpClient(MockEngine { request ->
            val after = request.url.parameters["after"].orEmpty()
            queries += after
            if (failLatest) {
                respond("""{"error":"storage_unavailable"}""", HttpStatusCode.ServiceUnavailable, jsonHeaders)
            } else {
                respond("""{"events":[],"nextCursor":"42","hasMore":false}""", HttpStatusCode.OK, jsonHeaders)
            }
        }) { followRedirects = false }.use { http ->
            val client = TaskScheduleClient(http) { "https://home.example.com" }
            val store = InMemoryScheduleNotificationStore()
            val dispatcher = FakeDispatcher(allowed = true)
            val scheduler = FakeScheduler()
            val controller = ScheduleNotificationsController(
                store = store,
                dispatcher = dispatcher,
                scheduler = scheduler,
                fetchEvents = { token, after, limit -> client.events(token, after, limit) },
            )
            controller.bindSession("https://home.example.com", "alice", "tok_alice_0123456789abcdef", AuthMode.ACCOUNT)
            val ownerKey = notificationOwnerKey("https://home.example.com", "alice")

            // 1) Bootstrap fails -> MUST NOT report enabled or schedule WorkManager!
            assertFalse(controller.enableNotifications())
            assertFalse(controller.enabled)
            assertFalse(store.load(ownerKey).enabled)
            assertNull(store.load(ownerKey).cursor)
            assertTrue(scheduler.scheduled.isEmpty())
            assertNotNull(controller.error)

            // 2) Bootstrap succeeds -> persists cursor "42" FIRST, creates channel, schedules WorkManager.
            failLatest = false
            assertTrue(controller.enableNotifications())
            assertTrue(controller.enabled)
            assertTrue(dispatcher.channelEnsured)
            assertEquals("42", store.load(ownerKey).cursor)
            assertEquals(listOf("latest", "latest"), queries)
            assertEquals(1, scheduler.scheduled.size)

            // 3) Disable then re-enable -> MUST resume existing cursor "42" without calling after=latest again!
            controller.disableNotifications()
            assertFalse(controller.enabled)
            assertEquals("42", store.load(ownerKey).cursor)

            assertTrue(controller.enableNotifications())
            assertTrue(controller.enabled)
            assertEquals("42", store.load(ownerKey).cursor)
            assertEquals(2, queries.size) // No extra after=latest call!
        }
    }

    @Test
    fun syncEnginePostsPrivacySafeNotificationsWithStableIdsHandlesDisplayFailureAndCollapsesBacklogStorm() = runTest {
        val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
        val secretContent = "绝密提示词：银行卡密码123456"
        val ownerKey = notificationOwnerKey("https://home.example.com", "alice")
        val storage = InMemoryConnectionStorage(
            StoredConnection("https://home.example.com", "tok_alice_0123456789abcdef", "alice", AuthMode.ACCOUNT),
        )
        val store = InMemoryScheduleNotificationStore().apply {
            save(ownerKey, load(ownerKey).copy(enabled = true, cursor = "10"))
        }
        val dispatcher = FakeDispatcher(allowed = true)
        val scheduler = FakeScheduler()

        // Part A: 2 events, display fails on 2nd -> cursor advances only to 1st; retry delivers 2nd cleanly.
        var syncStep = 0
        HttpClient(MockEngine { request ->
            val after = request.url.parameters["after"]
            when (syncStep) {
                0 -> {
                    assertEquals("10", after)
                    respond(
                        """{"events":[
                            {"cursor":"11","id":"ev_1","botId":"abu","kind":"reminder","status":"reminded","at":"2026-12-02T01:00:00Z","content":"$secretContent","planId":"plan_1"},
                            {"cursor":"12","id":"ev_2","botId":"abu","kind":"task","status":"completed","at":"2026-12-02T01:01:00Z","taskId":"task_2"}
                        ],"nextCursor":"12","hasMore":false}""",
                        HttpStatusCode.OK,
                        jsonHeaders,
                    )
                }
                1 -> {
                    assertEquals("11", after)
                    respond(
                        """{"events":[
                            {"cursor":"12","id":"ev_2","botId":"abu","kind":"task","status":"completed","at":"2026-12-02T01:01:00Z","taskId":"task_2"}
                        ],"nextCursor":"12","hasMore":false}""",
                        HttpStatusCode.OK,
                        jsonHeaders,
                    )
                }
                else -> {
                    // Backlog storm: 5 events on page 1 -> must collapse into 1 summary notification!
                    assertEquals("12", after)
                    val rows = (13..17).joinToString(",") { n ->
                        """{"cursor":"$n","id":"ev_$n","botId":"abu","kind":"reminder","status":"reminded","at":"2026-12-02T01:$n:00Z","content":"$secretContent","planId":"plan_$n"}"""
                    }
                    respond("""{"events":[$rows],"nextCursor":"17","hasMore":false}""", HttpStatusCode.OK, jsonHeaders)
                }
            }
        }) { followRedirects = false }.use { http ->
            val engine = TaskEventSyncEngine(
                connectionStorage = storage,
                allowCleartext = false,
                store = store,
                dispatcher = dispatcher,
                scheduler = scheduler,
                clientFactory = { url -> TaskScheduleClient(http) { url } },
            )

            // Post 1 succeeds, post 2 fails -> cursor stops at 11, returns Retry!
            var calls = 0
            val partialDispatcher = object : TaskNotificationDispatcher {
                override fun ensureChannel() = dispatcher.ensureChannel()
                override fun canPostNotifications() = true
                override fun post(payload: NotificationPayload): Boolean {
                    calls++
                    return if (calls == 2) false else dispatcher.post(payload)
                }
                override fun cancelOwnerNotifications(ownerKey: String, knownIds: Set<Int>) =
                    dispatcher.cancelOwnerNotifications(ownerKey, knownIds)
            }
            val partialEngine = TaskEventSyncEngine(
                connectionStorage = storage,
                allowCleartext = false,
                store = store,
                dispatcher = partialDispatcher,
                scheduler = scheduler,
                clientFactory = { url -> TaskScheduleClient(http) { url } },
            )
            assertEquals(SyncOutcome.Retry, partialEngine.syncOnce(ownerKey))
            assertEquals("11", store.load(ownerKey).cursor)
            assertEquals(1, dispatcher.posted.size)

            // Privacy check: notification must NEVER expose reminder content, username, URL, or token!
            val firstNotif = dispatcher.posted.single()
            assertEquals(stableEventNotificationId(ownerKey, "ev_1"), firstNotif.id)
            assertFalse(firstNotif.title.contains(secretContent))
            assertFalse(firstNotif.text.contains(secretContent))
            assertFalse(firstNotif.text.contains("alice"))
            assertFalse(firstNotif.text.contains("tok_alice"))
            assertEquals(NotificationRoute(ownerKey, "abu", "reminder", "plan_1", null), firstNotif.route)

            // Retry picks up cleanly from cursor 11 and posts ev_2.
            syncStep = 1
            assertEquals(SyncOutcome.Success, engine.syncOnce(ownerKey))
            assertEquals("12", store.load(ownerKey).cursor)
            assertEquals(2, dispatcher.posted.size)
            assertNotEquals(dispatcher.posted[0].id, dispatcher.posted[1].id)

            // Storm protection: 5 events collapse into ONE summary notification without leaking content!
            syncStep = 2
            assertEquals(SyncOutcome.Success, engine.syncOnce(ownerKey))
            assertEquals("17", store.load(ownerKey).cursor)
            assertEquals(3, dispatcher.posted.size)
            val summary = dispatcher.posted.last()
            assertTrue(summary.text.contains("5"))
            assertFalse(summary.text.contains(secretContent))
        }
    }

    @Test
    fun syncAbortsAndCancelsOnAccountSwitchDevModeKeystoreLossOrPermissionRevoked() = runTest {
        var httpCalls = 0
        HttpClient(MockEngine {
            httpCalls++
            respond("""{"events":[],"nextCursor":"99","hasMore":false}""", HttpStatusCode.OK)
        }) { followRedirects = false }.use { http ->
            val aliceOwner = notificationOwnerKey("https://home.example.com", "alice")
            val store = InMemoryScheduleNotificationStore().apply {
                save(aliceOwner, load(aliceOwner).copy(enabled = true, cursor = "10", postedNotificationIds = setOf(101)))
            }
            val dispatcher = FakeDispatcher(allowed = true)
            val scheduler = FakeScheduler()

            // 1) Switched to Bob -> Alice's worker MUST stop, cancel work & Alice's notifications, ZERO HTTP calls!
            val bobStorage = InMemoryConnectionStorage(
                StoredConnection("https://home.example.com", "tok_bob_0123456789abcdef", "bob", AuthMode.ACCOUNT),
            )
            val engineBob = TaskEventSyncEngine(bobStorage, false, store, dispatcher, scheduler) { url ->
                TaskScheduleClient(http) { url }
            }
            assertEquals(SyncOutcome.Stopped, engineBob.syncOnce(aliceOwner))
            assertEquals(0, httpCalls)
            assertTrue(aliceOwner in scheduler.cancelledOwners)
            assertTrue(dispatcher.cancelledOwners.any { it.first == aliceOwner && 101 in it.second })

            // 2) Dev token mode / empty token (e.g. keystore unreadable) -> stops immediately, ZERO HTTP calls!
            val devStorage = InMemoryConnectionStorage(
                StoredConnection("http://127.0.0.1:8080", "d".repeat(32), "", AuthMode.DEV_TOKEN),
            )
            val engineDev = TaskEventSyncEngine(devStorage, true, store, dispatcher, scheduler) { url ->
                TaskScheduleClient(http) { url }
            }
            assertEquals(SyncOutcome.Stopped, engineDev.syncOnce(aliceOwner))
            assertEquals(0, httpCalls)

            // 3) Permission revoked -> does NOT advance cursor or call API!
            val aliceStorage = InMemoryConnectionStorage(
                StoredConnection("https://home.example.com", "tok_alice_0123456789abcdef", "alice", AuthMode.ACCOUNT),
            )
            val blockedDispatcher = FakeDispatcher(allowed = false)
            val engineBlocked = TaskEventSyncEngine(aliceStorage, false, store, blockedDispatcher, scheduler) { url ->
                TaskScheduleClient(http) { url }
            }
            assertEquals(SyncOutcome.PermissionBlocked, engineBlocked.syncOnce(aliceOwner))
            assertEquals(0, httpCalls)
            assertEquals("10", store.load(aliceOwner).cursor)
        }
    }

    @Test
    fun logoutAndAccountDeletionCancelOwnerWorkClearNotificationsAndWipeCursor() = runTest {
        val store = InMemoryScheduleNotificationStore()
        val dispatcher = FakeDispatcher(allowed = true)
        val scheduler = FakeScheduler()
        val controller = ScheduleNotificationsController(
            store = store,
            dispatcher = dispatcher,
            scheduler = scheduler,
            fetchEvents = { _, _, _ -> error("not needed") },
        )
        val ownerKey = notificationOwnerKey("https://home.example.com", "alice")
        store.save(ownerKey, store.load(ownerKey).copy(enabled = true, cursor = "55", postedNotificationIds = setOf(77, 88)))
        controller.bindSession("https://home.example.com", "alice", "tok_alice_0123456789abcdef", AuthMode.ACCOUNT)
        assertTrue(controller.enabled)

        controller.clearIdentity("https://home.example.com", "alice")
        assertFalse(controller.enabled)
        assertNull(store.load(ownerKey).cursor)
        assertTrue(ownerKey in scheduler.cancelledOwners)
        assertTrue(dispatcher.cancelledOwners.any { it.first == ownerKey && it.second == setOf(77, 88) })
    }

    @Test
    fun inFlightHttpBlockedAcrossAccountSwitchNeverPostsAdvancesCursorOrWritesBackError() = runTest {
        val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
        val aliceOwner = notificationOwnerKey("https://home.example.com", "alice")
        val bobOwner = notificationOwnerKey("https://home.example.com", "bob")

        // Verify all 4 response kinds released AFTER switching from Alice to Bob:
        // (1) single event, (2) 5-event summary storm, (3) empty page, (4) 401 unauthorized.
        val scenarios = listOf(
            "single" to Pair(
                HttpStatusCode.OK,
                """{"events":[{"cursor":"11","id":"ev_11","botId":"abu","kind":"reminder","status":"reminded","at":"2026-12-02T01:11:00Z","content":"secret-alice","planId":"p1"}],"nextCursor":"11","hasMore":false}""",
            ),
            "summary" to Pair(
                HttpStatusCode.OK,
                """{"events":[${(11..15).joinToString(",") { n ->
                    """{"cursor":"$n","id":"ev_$n","botId":"abu","kind":"reminder","status":"reminded","at":"2026-12-02T01:$n:00Z","content":"secret-alice","planId":"p$n"}"""
                }}],"nextCursor":"15","hasMore":false}""",
            ),
            "empty" to Pair(
                HttpStatusCode.OK,
                """{"events":[],"nextCursor":"10","hasMore":false}""",
            ),
            "unauthorized" to Pair(
                HttpStatusCode.Unauthorized,
                """{"error":"unauthorized"}""",
            ),
        )

        for ((label, responseSpec) in scenarios) {
            val enteredHttp = CompletableDeferred<Unit>()
            val releaseHttp = CompletableDeferred<Unit>()
            val storage = InMemoryConnectionStorage(
                StoredConnection("https://home.example.com", "tok_alice_v1_0123456789abcdef", "alice", AuthMode.ACCOUNT),
            )
            val store = InMemoryScheduleNotificationStore().apply {
                save(aliceOwner, load(aliceOwner).copy(enabled = true, cursor = "10"))
                activeOwnerKey = aliceOwner
            }
            val dispatcher = FakeDispatcher(allowed = true)
            val scheduler = FakeScheduler()
            val gate = NotificationSyncGate()

            HttpClient(MockEngine {
                enteredHttp.complete(Unit)
                releaseHttp.await()
                respond(responseSpec.second, responseSpec.first, jsonHeaders)
            }) { followRedirects = false }.use { http ->
                val engine = TaskEventSyncEngine(
                    connectionStorage = storage,
                    allowCleartext = false,
                    store = store,
                    dispatcher = dispatcher,
                    scheduler = scheduler,
                    syncGate = gate,
                    clientFactory = { url -> TaskScheduleClient(http) { url } },
                )
                val controller = ScheduleNotificationsController(
                    store = store,
                    dispatcher = dispatcher,
                    scheduler = scheduler,
                    syncGate = gate,
                    fetchEvents = { _, _, _ -> error("unused") },
                )
                controller.bindSession("https://home.example.com", "alice", "tok_alice_v1_0123456789abcdef", AuthMode.ACCOUNT)

                var outcome: SyncOutcome? = null
                val syncJob = launch { outcome = engine.syncOnce(aliceOwner) }
                enteredHttp.await()

                // Switch device from Alice -> Bob while Alice's authenticated GET is held in flight!
                storage.clearToken()
                controller.clearIdentity("https://home.example.com", "alice")
                storage.save(StoredConnection("https://home.example.com", "tok_bob_v1_0123456789abcdef", "bob", AuthMode.ACCOUNT))
                store.save(bobOwner, store.load(bobOwner).copy(enabled = true, cursor = "200"))
                controller.bindSession("https://home.example.com", "bob", "tok_bob_v1_0123456789abcdef", AuthMode.ACCOUNT)
                val bobCancelsBefore = scheduler.cancelledOwners.count { it == bobOwner }

                // Release held HTTP response for Alice.
                releaseHttp.complete(Unit)
                syncJob.join()

                assertEquals(SyncOutcome.Stopped, outcome, "Scenario '$label' must stop cleanly")
                assertTrue(dispatcher.posted.isEmpty(), "Scenario '$label' must post 0 notifications")
                assertNull(store.load(aliceOwner).cursor, "Scenario '$label' must not write back Alice cursor")
                assertNull(store.load(aliceOwner).lastSyncError, "Scenario '$label' must not write back Alice error")
                assertNull(store.load(aliceOwner).lastSyncAtEpochMs, "Scenario '$label' must not write back Alice sync time")
                assertEquals("tok_bob_v1_0123456789abcdef", storage.load().token, "Bob token intact ($label)")
                assertEquals("200", store.load(bobOwner).cursor, "Bob cursor intact ($label)")
                assertEquals(bobCancelsBefore, scheduler.cancelledOwners.count { it == bobOwner }, "Must not cancel Bob ($label)")
            }
        }
    }

    @Test
    fun sameAccountReloginAndToggleOffOnDuringBlockedHttpNeverCrossGeneration() = runTest {
        val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
        val aliceOwner = notificationOwnerKey("https://home.example.com", "alice")
        val eventPayload = """{"events":[{"cursor":"11","id":"ev_old","botId":"abu","kind":"reminder","status":"reminded","at":"2026-12-02T01:11:00Z","content":"old-gen","planId":"p1"}],"nextCursor":"11","hasMore":false}"""

        // Case A: Same-account re-login (same server + same username, new token).
        run {
            val enteredHttp = CompletableDeferred<Unit>()
            val releaseHttp = CompletableDeferred<Unit>()
            val storage = InMemoryConnectionStorage(
                StoredConnection("https://home.example.com", "tok_alice_gen1_0123456789abcd", "alice", AuthMode.ACCOUNT),
            )
            val store = InMemoryScheduleNotificationStore().apply {
                save(aliceOwner, load(aliceOwner).copy(enabled = true, cursor = "10"))
                activeOwnerKey = aliceOwner
            }
            val dispatcher = FakeDispatcher(allowed = true)
            val scheduler = FakeScheduler()
            val gate = NotificationSyncGate()

            HttpClient(MockEngine {
                enteredHttp.complete(Unit)
                releaseHttp.await()
                respond(eventPayload, HttpStatusCode.OK, jsonHeaders)
            }) { followRedirects = false }.use { http ->
                val engine = TaskEventSyncEngine(
                    connectionStorage = storage,
                    allowCleartext = false,
                    store = store,
                    dispatcher = dispatcher,
                    scheduler = scheduler,
                    syncGate = gate,
                    clientFactory = { url -> TaskScheduleClient(http) { url } },
                )
                val controller = ScheduleNotificationsController(
                    store = store,
                    dispatcher = dispatcher,
                    scheduler = scheduler,
                    syncGate = gate,
                    fetchEvents = { _, _, _ -> local.abu.data.TaskEventPage(emptyList(), "50", false) },
                )
                controller.bindSession("https://home.example.com", "alice", "tok_alice_gen1_0123456789abcd", AuthMode.ACCOUNT)

                var outcome: SyncOutcome? = null
                val job = launch { outcome = engine.syncOnce(aliceOwner) }
                enteredHttp.await()

                // Logout Alice gen1, then re-login as Alice gen2 and re-enable notifications at cursor "50".
                storage.clearToken()
                controller.clearIdentity("https://home.example.com", "alice")
                storage.save(StoredConnection("https://home.example.com", "tok_alice_gen2_0123456789abcd", "alice", AuthMode.ACCOUNT))
                controller.bindSession("https://home.example.com", "alice", "tok_alice_gen2_0123456789abcd", AuthMode.ACCOUNT)
                assertTrue(controller.enableNotifications())
                val cancelsAfterEnable = scheduler.cancelledOwners.size

                releaseHttp.complete(Unit)
                job.join()

                assertEquals(SyncOutcome.Stopped, outcome)
                assertTrue(dispatcher.posted.isEmpty())
                assertEquals("50", store.load(aliceOwner).cursor)
                assertEquals(cancelsAfterEnable, scheduler.cancelledOwners.size) // MUST NOT cancel new Alice's work!
            }
        }

        // Case B: Same token, user toggles notifications OFF then back ON while old HTTP is in flight.
        run {
            val enteredHttp = CompletableDeferred<Unit>()
            val releaseHttp = CompletableDeferred<Unit>()
            val storage = InMemoryConnectionStorage(
                StoredConnection("https://home.example.com", "tok_alice_same_0123456789abcd", "alice", AuthMode.ACCOUNT),
            )
            val store = InMemoryScheduleNotificationStore().apply {
                save(aliceOwner, load(aliceOwner).copy(enabled = true, cursor = "10"))
                activeOwnerKey = aliceOwner
            }
            val dispatcher = FakeDispatcher(allowed = true)
            val scheduler = FakeScheduler()
            val gate = NotificationSyncGate()

            HttpClient(MockEngine {
                enteredHttp.complete(Unit)
                releaseHttp.await()
                respond(eventPayload, HttpStatusCode.OK, jsonHeaders)
            }) { followRedirects = false }.use { http ->
                val engine = TaskEventSyncEngine(
                    connectionStorage = storage,
                    allowCleartext = false,
                    store = store,
                    dispatcher = dispatcher,
                    scheduler = scheduler,
                    syncGate = gate,
                    clientFactory = { url -> TaskScheduleClient(http) { url } },
                )
                val controller = ScheduleNotificationsController(
                    store = store,
                    dispatcher = dispatcher,
                    scheduler = scheduler,
                    syncGate = gate,
                    fetchEvents = { _, _, _ -> error("should resume existing cursor") },
                )
                controller.bindSession("https://home.example.com", "alice", "tok_alice_same_0123456789abcd", AuthMode.ACCOUNT)

                var outcome: SyncOutcome? = null
                val job = launch { outcome = engine.syncOnce(aliceOwner) }
                enteredHttp.await()

                controller.disableNotifications()
                assertTrue(controller.enableNotifications())
                val cancelsAfterReenable = scheduler.cancelledOwners.size

                releaseHttp.complete(Unit)
                job.join()

                assertEquals(SyncOutcome.Stopped, outcome)
                assertTrue(dispatcher.posted.isEmpty())
                assertEquals("10", store.load(aliceOwner).cursor)
                assertEquals(cancelsAfterReenable, scheduler.cancelledOwners.size)
            }
        }
    }

    @Test
    fun postBeforeCleanupIsTrackedAndCancelledByImmediateSwitchCleanup() = runTest {
        val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
        val aliceOwner = notificationOwnerKey("https://home.example.com", "alice")
        val storage = InMemoryConnectionStorage(
            StoredConnection("https://home.example.com", "tok_alice_0123456789abcdef", "alice", AuthMode.ACCOUNT),
        )
        val store = InMemoryScheduleNotificationStore().apply {
            save(aliceOwner, load(aliceOwner).copy(enabled = true, cursor = "10"))
            activeOwnerKey = aliceOwner
        }
        val dispatcher = FakeDispatcher(allowed = true)
        val scheduler = FakeScheduler()
        val gate = NotificationSyncGate()

        HttpClient(MockEngine {
            respond(
                """{"events":[{"cursor":"11","id":"ev_race","botId":"abu","kind":"reminder","status":"reminded","at":"2026-12-02T01:11:00Z","content":"secret","planId":"p1"}],"nextCursor":"11","hasMore":false}""",
                HttpStatusCode.OK,
                jsonHeaders,
            )
        }) { followRedirects = false }.use { http ->
            val engine = TaskEventSyncEngine(
                connectionStorage = storage,
                allowCleartext = false,
                store = store,
                dispatcher = dispatcher,
                scheduler = scheduler,
                syncGate = gate,
                clientFactory = { url -> TaskScheduleClient(http) { url } },
            )
            val controller = ScheduleNotificationsController(
                store = store,
                dispatcher = dispatcher,
                scheduler = scheduler,
                syncGate = gate,
                fetchEvents = { _, _, _ -> error("unused") },
            )
            controller.bindSession("https://home.example.com", "alice", "tok_alice_0123456789abcdef", AuthMode.ACCOUNT)

            // Post wins lock first, then cleanup runs immediately -> posted ID MUST be cancelled!
            assertEquals(SyncOutcome.Success, engine.syncOnce(aliceOwner))
            val postedId = dispatcher.posted.single().id
            controller.clearIdentity("https://home.example.com", "alice")
            assertTrue(dispatcher.cancelledOwners.any { it.first == aliceOwner && postedId in it.second })
        }
    }
}
