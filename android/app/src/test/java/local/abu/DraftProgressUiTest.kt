package local.abu

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import local.abu.data.*
import local.abu.platform.createHealthHttpClient
import local.abu.ui.model.*
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.*

class DraftProgressUiTest {
    private val token = "p".repeat(32)

    private val html = "<!doctype html><html><head><link rel=\"stylesheet\" href=\"./app.css\"></head><body><h1>进度测试</h1><script src=\"./app.js\"></script></body></html>"
    private val css = "body { margin: 0; }"
    private val js = "window.addEventListener('message', function(e){ if(e.data==='abu-generated-v1'&&e.ports&&e.ports.length===1){ var p=e.ports[0]; p.onmessage=function(){}; p.start(); p.postMessage(JSON.stringify(['read'])); } });"

    private fun sha256(raw: String) = MessageDigest.getInstance("SHA-256").digest(raw.encodeToByteArray()).toHexString()

    private fun readyManifestJson(appId: String): String {
        val hHtml = sha256(html)
        val hCss = sha256(css)
        val hJs = sha256(js)
        val bundleHash = sha256(hHtml + hCss + hJs)
        return """
            {
              "schemaVersion": 1,
              "appId": "$appId",
              "version": 0,
              "hash": "$bundleHash",
              "entry": "index.html",
              "assets": [
                {"path":"index.html","mime":"text/html; charset=utf-8","size":${html.encodeToByteArray().size},"sha256":"$hHtml"},
                {"path":"app.css","mime":"text/css; charset=utf-8","size":${css.encodeToByteArray().size},"sha256":"$hCss"},
                {"path":"app.js","mime":"text/javascript; charset=utf-8","size":${js.encodeToByteArray().size},"sha256":"$hJs"}
              ]
            }
        """.trimIndent()
    }

    private fun bundleHash(): String = sha256(sha256(html) + sha256(css) + sha256(js))

    @Test
    fun subscribesOnceVerifiesManifestOnReadyBlocksPreviewWhilePendingAndKeepsRefreshUnblocked() = runBlocking<Unit> {
        withTimeout(15_000) {
            val root = Files.createTempDirectory("draft-progress-ready").toFile()
            val http = createHealthHttpClient()
            val progressSubscribes = AtomicInteger(0)
            val detailGets = AtomicInteger(0)
            val cancelPosts = AtomicInteger(0)
            val jobReadyOnServer = AtomicBoolean(false)
            val allowFinishStream = CountDownLatch(1)
            val reachedValidating = CountDownLatch(1)

            val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
            val worker = thread(isDaemon = true, name = "draft-progress-stub-1") {
                while (!server.isClosed) {
                    val socket = try { server.accept() } catch (_: SocketException) { break }
                    thread(isDaemon = true) {
                        try {
                            socket.soTimeout = 10_000
                            val input = BufferedInputStream(socket.getInputStream())
                            val (method, path) = readRequestHead(input) ?: return@thread
                            when {
                                method == "GET" && path == "/api/app-drafts/job-live/progress" -> {
                                    progressSubscribes.incrementAndGet()
                                    val out = socket.getOutputStream()
                                    out.write(
                                        ("HTTP/1.1 200 OK\r\n" +
                                            "Content-Type: text/event-stream\r\n" +
                                            "Cache-Control: no-store\r\n" +
                                            "Connection: close\r\n\r\n").encodeToByteArray(),
                                    )
                                    for (phase in listOf("queued", "waiting", "receiving", "validating")) {
                                        out.write("data: {\"phase\":\"$phase\"}\n\n".encodeToByteArray())
                                        out.flush()
                                    }
                                    reachedValidating.countDown()
                                    allowFinishStream.await(8, TimeUnit.SECONDS)
                                    jobReadyOnServer.set(true)
                                    out.write("data: {\"phase\":\"ready\"}\n\n".encodeToByteArray())
                                    out.flush()
                                }
                                method == "GET" && path == "/api/app-drafts/job-live" -> {
                                    detailGets.incrementAndGet()
                                    val body = if (jobReadyOnServer.get()) {
                                        """{"id":"job-live","botId":"abu","appId":"gen-prog","kind":"draft","status":"ready","name":"阅读记录","request":"记录页数","baseVersion":0,"hash":"${bundleHash()}","manifest":${readyManifestJson("gen-prog")}}"""
                                    } else {
                                        """{"id":"job-live","botId":"abu","appId":"gen-prog","kind":"draft","status":"running","name":"阅读记录","request":"记录页数","baseVersion":0}"""
                                    }
                                    writeHttp(socket, 200, body)
                                }
                                method == "GET" && path.startsWith("/api/app-drafts/job-live/assets/") -> {
                                    val asset = path.substringAfter("/assets/")
                                    val (content, mime) = when (asset) {
                                        "index.html" -> html to "text/html; charset=utf-8"
                                        "app.css" -> css to "text/css; charset=utf-8"
                                        else -> js to "text/javascript; charset=utf-8"
                                    }
                                    writeHttp(socket, 200, content, mime)
                                }
                                method == "POST" && path == "/api/app-drafts/job-live/cancel" -> {
                                    cancelPosts.incrementAndGet()
                                    writeHttp(socket, 200, """{"id":"job-live","botId":"abu","appId":"gen-prog","kind":"draft","status":"cancelled","name":"阅读记录","request":"记录页数","baseVersion":0}""")
                                }
                                else -> writeHttp(socket, 404, """{"error":"generated_not_found"}""")
                            }
                        } catch (_: Exception) {
                        } finally {
                            runCatching { socket.close() }
                        }
                    }
                }
            }

            try {
                val client = GeneratedAppsClient(http) { "http://127.0.0.1:${server.localPort}" }
                val state = GeneratedUiState(client, token, root, GeneratedOfflineEntries(root.resolve("dir")))

                // Open job detail (1st GET loads running draft summary).
                state.seeJob("job-live")
                assertEquals(1, detailGets.get())
                assertEquals("running", state.job?.summary?.status)
                assertNull(state.job?.manifest)

                // Start live progress subscription.
                val watch1 = launch { state.observeDraftProgress("job-live") }
                awaitCondition { reachedValidating.count == 0L && state.draftProgress?.phase == GeneratedDraftPhase.VALIDATING }

                // Duplicate call while already streaming MUST NOT open a second /progress stream.
                val watch2 = launch { state.observeDraftProgress("job-live") }
                watch2.join()
                assertEquals(1, progressSubscribes.get())

                // Pending phase MUST NOT block manual refresh, MUST NOT show fake percentage, and MUST NOT allow preview!
                assertFalse(state.busy)
                val validatingUi = describeDraftProgress(state.draftProgress!!)
                assertEquals("正在校验生成结果", validatingUi.title)
                assertFalse(validatingUi.title.contains("%"))
                assertFalse(validatingUi.detail.contains("%"))

                state.seeJob("job-live")
                assertEquals(2, detailGets.get(), "Manual refresh must remain unblocked during live streaming")
                assertEquals(1, progressSubscribes.get(), "Manual refresh must not re-subscribe /progress")

                state.preview(requireNotNull(state.job))
                assertTrue(state.route is GeneratedRoute.Job, "Pending draft without verified manifest must never open preview")

                // Let stream emit ready -> stream closes -> client runs ONE detail GET to verify hash/manifest!
                allowFinishStream.countDown()
                watch1.join()
                assertEquals(1, progressSubscribes.get())
                assertEquals(3, detailGets.get(), "Terminal phase must trigger exactly one detail verification GET")
                assertEquals(GeneratedDraftPhase.READY, state.draftProgress?.phase)
                assertEquals(DraftProgressStreamStatus.ENDED_TERMINAL, state.draftProgress?.streamStatus)
                assertFalse(state.draftProgress!!.verifyingTerminal)
                assertEquals("ready", state.job?.summary?.status)
                assertNotNull(state.job?.manifest)

                // Now preview succeeds because manifest was verified via detail GET.
                state.preview(requireNotNull(state.job))
                assertTrue(state.route is GeneratedRoute.View)
                assertEquals(0, cancelPosts.get())

                state.retire()
            } finally {
                allowFinishStream.countDown()
                runCatching { server.close() }
                worker.join(2000)
                http.close()
                root.deleteRecursively()
            }
        }
    }

    @Test
    fun cancelLeavingPageAndRetireWorkWithoutBlockingOrAffectingWorker() = runBlocking<Unit> {
        withTimeout(15_000) {
            val root = Files.createTempDirectory("draft-progress-cancel").toFile()
            val http = createHealthHttpClient()
            val progressSubscribes = AtomicInteger(0)
            val cancelPosts = AtomicInteger(0)
            val streamStarted = CountDownLatch(1)
            val releaseServer = CountDownLatch(1)
            val jobStatus = AtomicReference("running")

            val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
            val worker = thread(isDaemon = true, name = "draft-progress-stub-2") {
                while (!server.isClosed) {
                    val socket = try { server.accept() } catch (_: SocketException) { break }
                    thread(isDaemon = true) {
                        try {
                            socket.soTimeout = 10_000
                            val input = BufferedInputStream(socket.getInputStream())
                            val (method, path) = readRequestHead(input) ?: return@thread
                            when {
                                method == "GET" && path == "/api/app-drafts/job-c/progress" -> {
                                    progressSubscribes.incrementAndGet()
                                    val out = socket.getOutputStream()
                                    out.write(
                                        ("HTTP/1.1 200 OK\r\n" +
                                            "Content-Type: text/event-stream\r\n" +
                                            "Cache-Control: no-store\r\n" +
                                            "Connection: close\r\n\r\n").encodeToByteArray(),
                                    )
                                    out.write("data: {\"phase\":\"waiting\"}\n\n".encodeToByteArray())
                                    out.flush()
                                    streamStarted.countDown()
                                    releaseServer.await(8, TimeUnit.SECONDS)
                                }
                                method == "GET" && path == "/api/app-drafts/job-c" -> {
                                    writeHttp(socket, 200, """{"id":"job-c","botId":"abu","appId":"gen-c","kind":"draft","status":"${jobStatus.get()}","name":"工具","request":"需求","baseVersion":0}""")
                                }
                                method == "POST" && path == "/api/app-drafts/job-c/cancel" -> {
                                    cancelPosts.incrementAndGet()
                                    jobStatus.set("cancelled")
                                    writeHttp(socket, 200, """{"id":"job-c","botId":"abu","appId":"gen-c","kind":"draft","status":"cancelled","name":"工具","request":"需求","baseVersion":0}""")
                                }
                                else -> writeHttp(socket, 404, """{"error":"generated_not_found"}""")
                            }
                        } catch (_: Exception) {
                        } finally {
                            runCatching { socket.close() }
                        }
                    }
                }
            }

            try {
                val client = GeneratedAppsClient(http) { "http://127.0.0.1:${server.localPort}" }
                val state = GeneratedUiState(client, token, root, GeneratedOfflineEntries(root.resolve("dir")))

                // 1) Leaving page cancels progress stream cleanly without calling POST /cancel.
                state.seeJob("job-c")
                val watchA = launch { state.observeDraftProgress("job-c") }
                awaitCondition { streamStarted.count == 0L && state.draftProgress?.phase == GeneratedDraftPhase.WAITING }
                assertEquals("等待模型返回正文", describeDraftProgress(state.draftProgress!!).title)

                state.back()
                watchA.join()
                assertEquals(GeneratedRoute.Center, state.route)
                assertNull(state.draftProgress)
                assertEquals(0, cancelPosts.get(), "Leaving page must never cancel the server worker")

                // 2) Re-enter and explicitly cancel while stream is open -> cancel is NOT blocked!
                state.seeJob("job-c")
                val watchB = launch { state.observeDraftProgress("job-c") }
                awaitCondition { state.draftProgress?.phase == GeneratedDraftPhase.WAITING }
                assertFalse(state.busy)
                state.cancel("job-c")
                watchB.join()
                assertEquals(1, cancelPosts.get())
                assertEquals("cancelled", state.job?.summary?.status)

                state.retire()
            } finally {
                releaseServer.countDown()
                runCatching { server.close() }
                worker.join(2000)
                http.close()
                root.deleteRecursively()
            }
        }
    }

    @Test
    fun proposalNeverSubscribesOldServerAndDisconnectDoNotLoopAndUnauthorizedClearsState() = runBlocking<Unit> {
        withTimeout(15_000) {
            val root = Files.createTempDirectory("draft-progress-compat").toFile()
            val http = createHealthHttpClient()
            val progressCalls = CopyOnWriteArrayList<String>()
            val unauthorizedTokens = CopyOnWriteArrayList<String>()

            val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
            val worker = thread(isDaemon = true, name = "draft-progress-stub-3") {
                while (!server.isClosed) {
                    val socket = try { server.accept() } catch (_: SocketException) { break }
                    thread(isDaemon = true) {
                        try {
                            socket.soTimeout = 5_000
                            val input = BufferedInputStream(socket.getInputStream())
                            val (method, path) = readRequestHead(input) ?: return@thread
                            when {
                                method == "GET" && path == "/api/app-drafts/job-prop" -> {
                                    writeHttp(socket, 200, """{"id":"job-prop","botId":"abu","appId":"gen-p","kind":"proposal","status":"running","request":"修改数据","baseVersion":0}""")
                                }
                                method == "GET" && path == "/api/app-drafts/job-old" -> {
                                    writeHttp(socket, 200, """{"id":"job-old","botId":"abu","appId":"gen-o","kind":"draft","status":"running","name":"旧服务","request":"需求","baseVersion":0}""")
                                }
                                method == "GET" && path == "/api/app-drafts/job-old/progress" -> {
                                    progressCalls += path
                                    writeHttp(socket, 404, """{"error":"generated_not_found"}""")
                                }
                                method == "GET" && path == "/api/app-drafts/job-drop" -> {
                                    writeHttp(socket, 200, """{"id":"job-drop","botId":"abu","appId":"gen-d","kind":"draft","status":"running","name":"断流","request":"需求","baseVersion":0}""")
                                }
                                method == "GET" && path == "/api/app-drafts/job-drop/progress" -> {
                                    progressCalls += path
                                    val out = socket.getOutputStream()
                                    out.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n".encodeToByteArray())
                                    out.write("data: {\"phase\":\"receiving\"}\n\n".encodeToByteArray())
                                    out.flush()
                                    socket.close()
                                }
                                method == "GET" && path == "/api/app-drafts/job-fail" -> {
                                    writeHttp(socket, 200, """{"id":"job-fail","botId":"abu","appId":"gen-f","kind":"draft","status":"failed","name":"超时","request":"需求","baseVersion":0,"error":"model_timeout"}""")
                                }
                                method == "GET" && path == "/api/app-drafts/job-fail/progress" -> {
                                    progressCalls += path
                                    writeHttp(socket, 200, "data: {\"phase\":\"waiting\"}\n\ndata: {\"phase\":\"failed\"}\n\n", "text/event-stream")
                                }
                                method == "GET" && path == "/api/app-drafts/job-401" -> {
                                    writeHttp(socket, 200, """{"id":"job-401","botId":"abu","appId":"gen-u","kind":"draft","status":"running","name":"鉴权","request":"需求","baseVersion":0}""")
                                }
                                method == "GET" && path == "/api/app-drafts/job-401/progress" -> {
                                    progressCalls += path
                                    writeHttp(socket, 401, """{"error":"unauthorized"}""")
                                }
                                else -> writeHttp(socket, 404, """{"error":"generated_not_found"}""")
                            }
                        } catch (_: Exception) {
                        } finally {
                            runCatching { socket.close() }
                        }
                    }
                }
            }

            try {
                val client = GeneratedAppsClient(http) { "http://127.0.0.1:${server.localPort}" }
                val state = GeneratedUiState(
                    client = client,
                    token = token,
                    root = root,
                    offlineEntries = GeneratedOfflineEntries(root.resolve("dir")),
                    onUnauthorized = { unauthorizedTokens += it },
                )

                // 1) Proposal jobs MUST NEVER subscribe to /progress.
                state.seeJob("job-prop")
                state.observeDraftProgress("job-prop")
                assertTrue(progressCalls.isEmpty())
                assertNull(state.draftProgress)

                // 2) Old server returning 404 degrades gracefully without reconnecting; manual refresh still works.
                state.seeJob("job-old")
                state.observeDraftProgress("job-old")
                assertEquals(listOf("/api/app-drafts/job-old/progress"), progressCalls)
                assertEquals(DraftProgressStreamStatus.UNSUPPORTED, state.draftProgress?.streamStatus)
                state.seeJob("job-old")
                assertEquals("running", state.job?.summary?.status)

                // 3) Mid-stream disconnect after receiving -> keeps last real phase, marks DISCONNECTED, no reconnect loop.
                state.seeJob("job-drop")
                state.observeDraftProgress("job-drop")
                assertEquals(2, progressCalls.size)
                assertEquals(GeneratedDraftPhase.RECEIVING, state.draftProgress?.phase)
                assertEquals(DraftProgressStreamStatus.DISCONNECTED, state.draftProgress?.streamStatus)
                assertEquals("正在接收代码", describeDraftProgress(state.draftProgress!!).title)

                // 4) Already-failed job loaded via seeJob does NOT even open /progress.
                state.seeJob("job-fail")
                state.observeDraftProgress("job-fail")
                assertEquals(2, progressCalls.size, "Terminal job detail should not open /progress")
                assertEquals(GeneratedJobFailureCategory.TIMEOUT, classifyGeneratedJobFailure(requireNotNull(state.job)).category)

                // 5) 401 on /progress clears state and notifies onUnauthorized(token).
                state.seeJob("job-401")
                state.observeDraftProgress("job-401")
                assertEquals(listOf(token), unauthorizedTokens)
                assertTrue(state.denial)
                assertEquals(GeneratedRoute.Center, state.route)
                assertNull(state.draftProgress)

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
    fun terminalFailedVerifiesErrorReadyWithoutVerifiedDetailBlocksPreviewAndRetireCancelsStream() = runBlocking<Unit> {
        withTimeout(15_000) {
            val root = Files.createTempDirectory("draft-progress-terminal-retire").toFile()
            val http = createHealthHttpClient()
            val failDetailCount = AtomicInteger(0)
            val unverifiedDetailCount = AtomicInteger(0)
            val retireStreamStarted = CountDownLatch(1)
            val releaseRetire = CountDownLatch(1)

            val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
            val worker = thread(isDaemon = true, name = "draft-progress-stub-4") {
                while (!server.isClosed) {
                    val socket = try { server.accept() } catch (_: SocketException) { break }
                    thread(isDaemon = true) {
                        try {
                            socket.soTimeout = 10_000
                            val input = BufferedInputStream(socket.getInputStream())
                            val (method, path) = readRequestHead(input) ?: return@thread
                            when {
                                method == "GET" && path == "/api/app-drafts/job-stream-fail" -> {
                                    val n = failDetailCount.incrementAndGet()
                                    if (n == 1) {
                                        writeHttp(socket, 200, """{"id":"job-stream-fail","botId":"abu","appId":"gen-sf","kind":"draft","status":"running","name":"超时测试","request":"需求","baseVersion":0}""")
                                    } else {
                                        writeHttp(socket, 200, """{"id":"job-stream-fail","botId":"abu","appId":"gen-sf","kind":"draft","status":"failed","name":"超时测试","request":"需求","baseVersion":0,"error":"model_timeout"}""")
                                    }
                                }
                                method == "GET" && path == "/api/app-drafts/job-stream-fail/progress" -> {
                                    writeHttp(socket, 200, "data: {\"phase\":\"waiting\"}\n\ndata: {\"phase\":\"failed\"}\n\n", "text/event-stream")
                                }
                                method == "GET" && path == "/api/app-drafts/job-unverified" -> {
                                    val n = unverifiedDetailCount.incrementAndGet()
                                    if (n == 1) {
                                        writeHttp(socket, 200, """{"id":"job-unverified","botId":"abu","appId":"gen-uv","kind":"draft","status":"running","name":"待核实","request":"需求","baseVersion":0}""")
                                    } else {
                                        // Simulate network drop when verifying terminal detail.
                                        socket.close()
                                    }
                                }
                                method == "GET" && path == "/api/app-drafts/job-unverified/progress" -> {
                                    writeHttp(socket, 200, "data: {\"phase\":\"receiving\"}\n\ndata: {\"phase\":\"ready\"}\n\n", "text/event-stream")
                                }
                                method == "GET" && path == "/api/app-drafts/job-retire" -> {
                                    writeHttp(socket, 200, """{"id":"job-retire","botId":"abu","appId":"gen-rt","kind":"draft","status":"running","name":"换身份","request":"需求","baseVersion":0}""")
                                }
                                method == "GET" && path == "/api/app-drafts/job-retire/progress" -> {
                                    val out = socket.getOutputStream()
                                    out.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n".encodeToByteArray())
                                    out.write("data: {\"phase\":\"receiving\"}\n\n".encodeToByteArray())
                                    out.flush()
                                    retireStreamStarted.countDown()
                                    releaseRetire.await(8, TimeUnit.SECONDS)
                                }
                                else -> writeHttp(socket, 404, """{"error":"generated_not_found"}""")
                            }
                        } catch (_: Exception) {
                        } finally {
                            runCatching { socket.close() }
                        }
                    }
                }
            }

            try {
                val client = GeneratedAppsClient(http) { "http://127.0.0.1:${server.localPort}" }
                val state = GeneratedUiState(client, token, root, GeneratedOfflineEntries(root.resolve("dir")))

                // 1) Stream emits failed -> single detail GET verifies model_timeout, no manifest, preview blocked.
                state.seeJob("job-stream-fail")
                state.observeDraftProgress("job-stream-fail")
                assertEquals(2, failDetailCount.get())
                val failedJob = requireNotNull(state.job)
                assertEquals("failed", failedJob.summary.status)
                assertNull(failedJob.manifest)
                assertEquals(GeneratedJobFailureCategory.TIMEOUT, classifyGeneratedJobFailure(failedJob).category)
                state.preview(failedJob)
                assertTrue(state.route is GeneratedRoute.Job)

                // 2) Stream emits ready, but detail verification GET drops -> preview stays blocked, UI does NOT claim verified!
                state.seeJob("job-unverified")
                state.observeDraftProgress("job-unverified")
                assertEquals(2, unverifiedDetailCount.get())
                assertNull(state.job?.manifest)
                assertEquals(DraftProgressStreamStatus.DISCONNECTED, state.draftProgress?.streamStatus)
                assertEquals("生成已就绪，待核实清单", describeDraftProgress(state.draftProgress!!).title)
                state.preview(requireNotNull(state.job))
                assertTrue(state.route is GeneratedRoute.Job, "Unverified ready event must never unlock preview")

                // 3) Retiring identity cancels live progress stream cleanly.
                state.seeJob("job-retire")
                val watch = launch { state.observeDraftProgress("job-retire") }
                awaitCondition { retireStreamStarted.count == 0L && state.draftProgress?.phase == GeneratedDraftPhase.RECEIVING }
                state.retire()
                watch.join()
                assertNull(state.draftProgress)
            } finally {
                releaseRetire.countDown()
                runCatching { server.close() }
                worker.join(2000)
                http.close()
                root.deleteRecursively()
            }
        }
    }

    private fun readRequestHead(input: BufferedInputStream): Pair<String, String>? {
        fun readLine(): String? {
            val buf = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) return if (buf.size() == 0) null else buf.toString("UTF-8")
                if (b == '\n'.code) break
                if (b != '\r'.code) buf.write(b)
            }
            return buf.toString("UTF-8")
        }
        val line = readLine() ?: return null
        val parts = line.split(' ')
        if (parts.size < 2) return null
        while (true) {
            val h = readLine() ?: break
            if (h.isEmpty()) break
        }
        return parts[0] to parts[1].substringBefore('?')
    }

    private fun writeHttp(socket: java.net.Socket, status: Int, text: String, contentType: String = "application/json") {
        val payload = text.encodeToByteArray()
        val reason = when (status) {
            200 -> "OK"
            401 -> "Unauthorized"
            else -> "Not Found"
        }
        val head = "HTTP/1.1 $status $reason\r\nContent-Type: $contentType\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().apply {
            write(head.encodeToByteArray())
            write(payload)
            flush()
        }
    }

    private suspend fun awaitCondition(timeoutMs: Long = 5_000, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate()) {
            if (System.currentTimeMillis() > deadline) fail("Timed out waiting for condition")
            delay(15)
        }
    }
}
