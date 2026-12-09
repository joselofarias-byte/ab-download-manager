package ir.amirab.downloader.downloaditem.http

import com.sun.net.httpserver.HttpServer
import ir.amirab.downloader.DownloadManager
import ir.amirab.downloader.DownloadManagerEvents
import ir.amirab.downloader.DownloadSettings
import ir.amirab.downloader.DownloaderRegistry
import ir.amirab.downloader.NewDownloadItemProps
import ir.amirab.downloader.connection.HttpDownloaderClient
import ir.amirab.downloader.connection.OkHttpHttpDownloaderClient
import ir.amirab.downloader.connection.UserAgentProvider
import ir.amirab.downloader.connection.proxy.AutoConfigurableProxyProvider
import ir.amirab.downloader.connection.proxy.ProxyStrategy
import ir.amirab.downloader.connection.proxy.ProxyStrategyProvider
import ir.amirab.downloader.connection.proxy.SystemProxySelectorProvider
import ir.amirab.downloader.db.DownloadListFileStorage
import ir.amirab.downloader.db.PartListFileStorage
import ir.amirab.downloader.db.TransactionalFileSaver
import ir.amirab.downloader.downloaditem.DownloadStatus
import ir.amirab.downloader.downloaditem.EmptyContext
import ir.amirab.downloader.utils.CoreHashUtil
import ir.amirab.downloader.utils.EmptyFileCreator
import ir.amirab.downloader.utils.IDiskStat
import ir.amirab.downloader.utils.OnDuplicateStrategy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.ServerSocket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

class CompletionAckIntegrationTest {
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("abdm-ack-test").toFile()
        CompletionAckValidator.allowLoopbackHttpForTests = true
        HttpDownloaderClient.allowLoopbackHttpPropagationRetryForTests = true
        HttpDownloaderClient.initialPropagationBackoffMs = longArrayOf(400L, 800L, 1200L, 1600L)
    }

    @After
    fun tearDown() {
        CompletionAckValidator.allowLoopbackHttpForTests = false
        HttpDownloaderClient.allowLoopbackHttpPropagationRetryForTests = false
        HttpDownloaderClient.initialPropagationBackoffMs = longArrayOf(400L, 800L, 1200L, 1600L)
        tempDir.deleteRecursively()
    }

    @Test
    fun validatorRejectsCrossOriginAndUnsafeAckUrls() {
        assertNull(
            CompletionAckValidator.validateAckUrl(
                downloadUrl = "https://downloads.example.test/d/tok1234567890abcdef/app.apk",
                candidateAckUrl = "https://other.example.test/ack/tok1234567890abcdef",
                allowLoopbackHttp = false,
            )
        )
        assertNull(
            CompletionAckValidator.validateAckUrl(
                downloadUrl = "https://downloads.example.test/d/tok1234567890abcdef/app.apk",
                candidateAckUrl = "http://downloads.example.test/ack/tok1234567890abcdef",
                allowLoopbackHttp = false,
            )
        )
        assertNull(
            CompletionAckValidator.validateAckUrl(
                downloadUrl = "https://downloads.example.test/d/tok1234567890abcdef/app.apk",
                candidateAckUrl = "https://downloads.example.test/not-ack/tok1234567890abcdef",
                allowLoopbackHttp = false,
            )
        )
        assertEquals(
            "https://downloads.example.test/ack/tok1234567890abcdef",
            CompletionAckValidator.validateAckUrl(
                downloadUrl = "https://downloads.example.test/d/tok1234567890abcdef/app.apk",
                candidateAckUrl = "https://downloads.example.test/ack/tok1234567890abcdef",
                allowLoopbackHttp = false,
            )
        )
    }

    @Test
    fun concurrent16DownloadVerifiesSha256AndSendsAckAndClosesGate() = runBlocking {
        val payload = Random(42).nextBytes(2 * 1024 * 1024 + 137)
        val expectedSha = sha256Hex(payload)
        val token = "tok_1234567890abcdef_1234567890abcdef"
        val gateOpen = AtomicBoolean(true)
        val maxConcurrent = AtomicInteger(0)
        val currentConcurrent = AtomicInteger(0)
        val ackBodies = CopyOnWriteArrayList<String>()

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 32)
        val port = server.address.port
        val executor = Executors.newFixedThreadPool(24)
        server.executor = executor
        server.createContext("/d/") { ex ->
            val active = currentConcurrent.incrementAndGet()
            maxConcurrent.accumulateAndGet(active, ::maxOf)
            try {
                if (!gateOpen.get() || ex.requestURI.path != "/d/$token/app.apk") {
                    ex.sendResponseHeaders(404, -1)
                    return@createContext
                }
                val rangeHdr = ex.requestHeaders.getFirst("Range")
                var start = 0
                var end = payload.size - 1
                var status = 200
                if (rangeHdr != null && rangeHdr.startsWith("bytes=")) {
                    val parts = rangeHdr.removePrefix("bytes=").split("-", limit = 2)
                    start = parts[0].toInt()
                    end = if (parts.size > 1 && parts[1].isNotEmpty()) minOf(end, parts[1].toInt()) else end
                    status = 206
                }
                val len = end - start + 1
                ex.responseHeaders.add("Accept-Ranges", "bytes")
                ex.responseHeaders.add("ETag", "\"$expectedSha\"")
                ex.responseHeaders.add("X-Jolufa-SHA256", expectedSha)
                ex.responseHeaders.add("X-Jolufa-Ack", "http://127.0.0.1:$port/ack/$token")
                if (status == 206) {
                    ex.responseHeaders.add("Content-Range", "bytes $start-$end/${payload.size}")
                }
                if (ex.requestMethod.equals("HEAD", ignoreCase = true)) {
                    ex.responseHeaders.add("Content-Length", len.toString())
                    ex.sendResponseHeaders(status, -1)
                    return@createContext
                }
                ex.sendResponseHeaders(status, len.toLong())
                Thread.sleep(15)
                ex.responseBody.use { out ->
                    out.write(payload, start, len)
                }
            } finally {
                currentConcurrent.decrementAndGet()
                ex.close()
            }
        }
        server.createContext("/ack/") { ex ->
            val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            ackBodies.add(body)
            gateOpen.set(false)
            val resp = """{"closed":true,"edge_pending":false}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
            ex.close()
        }
        server.start()

        val dm = createDownloadManager(defaultThreads = 32)
        try {
            val outDir = File(tempDir, "out").apply { mkdirs() }
            val completed = CompletableDeferred<Unit>()
            val collector = launch(Dispatchers.Default) {
                dm.listOfJobsEvents
                    .filter { it is DownloadManagerEvents.OnJobCompleted || it is DownloadManagerEvents.OnJobCanceled }
                    .first().let { event ->
                        if (event is DownloadManagerEvents.OnJobCompleted) {
                            completed.complete(Unit)
                        } else {
                            completed.completeExceptionally(
                                (event as DownloadManagerEvents.OnJobCanceled).e
                            )
                        }
                    }
            }
            val id = dm.addDownload(
                NewDownloadItemProps(
                    downloadItem = HttpDownloadItem(
                        id = -1,
                        link = "http://127.0.0.1:$port/d/$token/app.apk",
                        folder = outDir.absolutePath,
                        name = "app.apk",
                        preferredConnectionCount = 24,
                    ),
                    extraConfig = null,
                    onDuplicateStrategy = OnDuplicateStrategy.OverrideDownload,
                    context = EmptyContext,
                )
            )
            dm.resume(id, EmptyContext)
            withTimeout(20_000) { completed.await() }
            collector.cancel()

            val savedFile = File(outDir, "app.apk")
            assertTrue(savedFile.isFile)
            assertEquals(expectedSha, sha256Hex(savedFile.readBytes()))
            assertEquals(listOf("""{"sha256":"$expectedSha","size":${payload.size}}"""), ackBodies.toList())
            assertFalse("Gate should be closed after ack", gateOpen.get())
            assertTrue("Should cap connections at 16, observed max=${maxConcurrent.get()}", maxConcurrent.get() <= 16)
            assertTrue("Should use concurrent range connections, observed=${maxConcurrent.get()}", maxConcurrent.get() >= 2)
            val stored = dm.getDownloadList().first { it.id == id } as HttpDownloadItem
            assertEquals(DownloadStatus.Completed, stored.status)
            assertEquals(expectedSha, stored.serverSha256)
            assertNull(stored.completionAckUrl)
        } finally {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    @Test
    fun corruptPayloadFailsValidationAndNeverSendsAck() = checkShaMismatch(userProvidesChecksum = false)

    @Test
    fun userChecksumMismatchPreventsAckEvenWhenServerChecksumMatches() = checkShaMismatch(userProvidesChecksum = true)

    private fun checkShaMismatch(userProvidesChecksum: Boolean) = runBlocking {
        val realPayload = Random(7).nextBytes(256 * 1024)
        val wrongSha = "0".repeat(64)
        val serverSha = if (userProvidesChecksum) sha256Hex(realPayload) else wrongSha
        val token = "tok_corrupt_1234567890abcdef"
        val ackCalled = AtomicBoolean(false)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 16)
        val port = server.address.port
        val executor = Executors.newFixedThreadPool(8)
        server.executor = executor
        server.createContext("/d/") { ex ->
            ex.responseHeaders.add("Accept-Ranges", "bytes")
            ex.responseHeaders.add("X-Jolufa-SHA256", serverSha)
            ex.responseHeaders.add("X-Jolufa-Ack", "http://127.0.0.1:$port/ack/$token")
            val rangeHdr = ex.requestHeaders.getFirst("Range")
            var start = 0
            var end = realPayload.size - 1
            var status = 200
            if (rangeHdr != null && rangeHdr.startsWith("bytes=")) {
                val parts = rangeHdr.removePrefix("bytes=").split("-", limit = 2)
                start = parts[0].toInt()
                end = if (parts.size > 1 && parts[1].isNotEmpty()) minOf(end, parts[1].toInt()) else end
                status = 206
                ex.responseHeaders.add("Content-Range", "bytes $start-$end/${realPayload.size}")
            }
            val len = end - start + 1
            if (ex.requestMethod.equals("HEAD", ignoreCase = true)) {
                ex.responseHeaders.add("Content-Length", len.toString())
                ex.sendResponseHeaders(status, -1)
            } else {
                ex.sendResponseHeaders(status, len.toLong())
                ex.responseBody.use { it.write(realPayload, start, len) }
            }
            ex.close()
        }
        server.createContext("/ack/") { ex ->
            ackCalled.set(true)
            ex.sendResponseHeaders(200, -1)
            ex.close()
        }
        server.start()

        val dm = createDownloadManager(defaultThreads = 4)
        try {
            val outDir = File(tempDir, "out-corrupt").apply { mkdirs() }
            val canceled = CompletableDeferred<Throwable>()
            val collector = launch(Dispatchers.Default) {
                dm.listOfJobsEvents
                    .filter { it is DownloadManagerEvents.OnJobCompleted || it is DownloadManagerEvents.OnJobCanceled }
                    .first().let { event ->
                        if (event is DownloadManagerEvents.OnJobCanceled) {
                            canceled.complete(event.e)
                        } else {
                            canceled.completeExceptionally(AssertionError("Expected failure on SHA mismatch"))
                        }
                    }
            }
            val id = dm.addDownload(
                NewDownloadItemProps(
                    downloadItem = HttpDownloadItem(
                        id = -1,
                        link = "http://127.0.0.1:$port/d/$token/bad.apk",
                        folder = outDir.absolutePath,
                        name = "bad.apk",
                        fileChecksum = if (userProvidesChecksum) "SHA-256:$wrongSha" else null,
                    ),
                    extraConfig = null,
                    onDuplicateStrategy = OnDuplicateStrategy.OverrideDownload,
                    context = EmptyContext,
                )
            )
            dm.resume(id, EmptyContext)
            val err = withTimeout(15_000) { canceled.await() }
            collector.cancel()
            assertTrue("Expected ChecksumMismatchException, got $err", err.toString().contains("ChecksumMismatchException"))
            assertFalse("Ack must NOT be called when SHA-256 fails", ackCalled.get())
            val stored = dm.getDownloadList().first { it.id == id }
            assertEquals(DownloadStatus.Error, stored.status)
        } finally {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    @Test
    fun abruptEdgeCloseDuringAckResponseStillCompletesVerifiedDownload() = runBlocking {
        val payload = Random(99).nextBytes(512 * 1024)
        val expectedSha = sha256Hex(payload)
        val token = "tok_edge_cut_1234567890abcdef"
        val ackReceived = CompletableDeferred<String>()

        val ackSocketServer = ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))
        val ackPort = ackSocketServer.localPort

        // Single raw HTTP server handling GET/HEAD on /d/ and abrupt close on /ack/ (same origin + same port)
        val unifiedThread = Thread {
            while (!ackSocketServer.isClosed) {
                val sock = runCatching { ackSocketServer.accept() }.getOrNull() ?: break
                Thread {
                    runCatching {
                        sock.use { s ->
                            val reader = s.getInputStream()
                            val headerBuf = StringBuilder()
                            while (true) {
                                val b = reader.read()
                                if (b == -1) break
                                headerBuf.append(b.toChar())
                                val len = headerBuf.length
                                if (len >= 4 && headerBuf.substring(len - 4) == "\r\n\r\n") break
                            }
                            val reqText = headerBuf.toString()
                            val firstLine = reqText.lineSequence().firstOrNull().orEmpty()
                            val parts = firstLine.split(" ")
                            val method = parts.getOrNull(0).orEmpty()
                            val path = parts.getOrNull(1).orEmpty()
                            if (path.startsWith("/ack/")) {
                                val clLine = reqText.lines().firstOrNull { it.lowercase().startsWith("content-length:") }
                                val cl = clLine?.substringAfter(":")?.trim()?.toIntOrNull() ?: 0
                                val bodyBytes = ByteArray(cl)
                                var off = 0
                                while (off < cl) {
                                    val r = reader.read(bodyBytes, off, cl - off)
                                    if (r <= 0) break
                                    off += r
                                }
                                ackReceived.complete(String(bodyBytes, Charsets.UTF_8))
                                // Abruptly close socket without HTTP response
                                return@use
                            }
                            val rangeLine = reqText.lines().firstOrNull { it.lowercase().startsWith("range:") }
                            var start = 0
                            var end = payload.size - 1
                            var code = 200
                            if (rangeLine != null) {
                                val rng = rangeLine.substringAfter(":").trim().removePrefix("bytes=").split("-", limit = 2)
                                start = rng[0].toInt()
                                end = if (rng.size > 1 && rng[1].isNotEmpty()) minOf(end, rng[1].toInt()) else end
                                code = 206
                            }
                            val len = end - start + 1
                            val hdr = buildString {
                                append("HTTP/1.1 $code OK\r\n")
                                append("Accept-Ranges: bytes\r\n")
                                append("Content-Length: $len\r\n")
                                if (code == 206) append("Content-Range: bytes $start-$end/${payload.size}\r\n")
                                append("X-Jolufa-SHA256: $expectedSha\r\n")
                                append("X-Jolufa-Ack: http://127.0.0.1:$ackPort/ack/$token\r\n")
                                append("Connection: close\r\n\r\n")
                            }
                            val out = s.getOutputStream()
                            out.write(hdr.toByteArray(Charsets.UTF_8))
                            if (method != "HEAD") {
                                out.write(payload, start, len)
                            }
                            out.flush()
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }

        val dm = createDownloadManager(defaultThreads = 4)
        try {
            val outDir = File(tempDir, "out-abrupt").apply { mkdirs() }
            val completed = CompletableDeferred<Unit>()
            val collector = launch(Dispatchers.Default) {
                dm.listOfJobsEvents
                    .filter { it is DownloadManagerEvents.OnJobCompleted || it is DownloadManagerEvents.OnJobCanceled }
                    .first().let { event ->
                        if (event is DownloadManagerEvents.OnJobCompleted) completed.complete(Unit)
                        else completed.completeExceptionally((event as DownloadManagerEvents.OnJobCanceled).e)
                    }
            }
            val id = dm.addDownload(
                NewDownloadItemProps(
                    downloadItem = HttpDownloadItem(
                        id = -1,
                        link = "http://127.0.0.1:$ackPort/d/$token/edge.apk",
                        folder = outDir.absolutePath,
                        name = "edge.apk",
                    ),
                    extraConfig = null,
                    onDuplicateStrategy = OnDuplicateStrategy.OverrideDownload,
                    context = EmptyContext,
                )
            )
            dm.resume(id, EmptyContext)
            withTimeout(15_000) { completed.await() }
            collector.cancel()
            val body = withTimeout(5_000) { ackReceived.await() }
            assertEquals("""{"sha256":"$expectedSha","size":${payload.size}}""", body)
            val stored = dm.getDownloadList().first { it.id == id }
            assertEquals(DownloadStatus.Completed, stored.status)
            assertEquals(expectedSha, sha256Hex(File(outDir, "edge.apk").readBytes()))
        } finally {
            ackSocketServer.close()
            unifiedThread.interrupt()
        }
    }

    @Test
    fun pauseAndResumePreservesSha256AndAckUntilFinished() = runBlocking {
        val payload = Random(123).nextBytes(1024 * 1024 + 77)
        val expectedSha = sha256Hex(payload)
        val token = "tok_resume_1234567890abcdef"
        val ackBodies = CopyOnWriteArrayList<String>()
        val allowFinish = AtomicBoolean(false)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 16)
        val port = server.address.port
        val executor = Executors.newFixedThreadPool(8)
        server.executor = executor
        server.createContext("/d/") { ex ->
            val rangeHdr = ex.requestHeaders.getFirst("Range")
            var start = 0
            var end = payload.size - 1
            var status = 200
            if (rangeHdr != null && rangeHdr.startsWith("bytes=")) {
                val parts = rangeHdr.removePrefix("bytes=").split("-", limit = 2)
                start = parts[0].toInt()
                end = if (parts.size > 1 && parts[1].isNotEmpty()) minOf(end, parts[1].toInt()) else end
                status = 206
                ex.responseHeaders.add("Content-Range", "bytes $start-$end/${payload.size}")
            }
            val len = end - start + 1
            ex.responseHeaders.add("Accept-Ranges", "bytes")
            ex.responseHeaders.add("X-Jolufa-SHA256", expectedSha)
            ex.responseHeaders.add("X-Jolufa-Ack", "http://127.0.0.1:$port/ack/$token")
            if (ex.requestMethod.equals("HEAD", ignoreCase = true)) {
                ex.responseHeaders.add("Content-Length", len.toString())
                ex.sendResponseHeaders(status, -1)
                ex.close()
                return@createContext
            }
            ex.sendResponseHeaders(status, len.toLong())
            ex.responseBody.use { out ->
                if (!allowFinish.get()) {
                    // Slow down transfer so pause happens mid-download
                    val chunk = minOf(len, 16384)
                    out.write(payload, start, chunk)
                    out.flush()
                    Thread.sleep(400)
                } else {
                    out.write(payload, start, len)
                }
            }
            ex.close()
        }
        server.createContext("/ack/") { ex ->
            ackBodies.add(ex.requestBody.readBytes().toString(Charsets.UTF_8))
            val resp = """{"closed":true,"edge_pending":false}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
            ex.close()
        }
        server.start()

        val dm = createDownloadManager(defaultThreads = 4)
        try {
            val outDir = File(tempDir, "out-resume").apply { mkdirs() }
            val id = dm.addDownload(
                NewDownloadItemProps(
                    downloadItem = HttpDownloadItem(
                        id = -1,
                        link = "http://127.0.0.1:$port/d/$token/resume.apk",
                        folder = outDir.absolutePath,
                        name = "resume.apk",
                    ),
                    extraConfig = null,
                    onDuplicateStrategy = OnDuplicateStrategy.OverrideDownload,
                    context = EmptyContext,
                )
            )
            dm.resume(id, EmptyContext)
            kotlinx.coroutines.delay(120)
            dm.pause(id, EmptyContext)
            assertTrue("No ack should be sent while paused", ackBodies.isEmpty())

            val completed = CompletableDeferred<Unit>()
            val collector = launch(Dispatchers.Default) {
                dm.listOfJobsEvents
                    .filter { it is DownloadManagerEvents.OnJobCompleted || it is DownloadManagerEvents.OnJobCanceled }
                    .first().let { event ->
                        if (event is DownloadManagerEvents.OnJobCompleted) completed.complete(Unit)
                        else completed.completeExceptionally((event as DownloadManagerEvents.OnJobCanceled).e)
                    }
            }
            allowFinish.set(true)
            dm.resume(id, EmptyContext)
            withTimeout(15_000) { completed.await() }
            collector.cancel()
            assertEquals(listOf("""{"sha256":"$expectedSha","size":${payload.size}}"""), ackBodies.toList())
            assertEquals(expectedSha, sha256Hex(File(outDir, "resume.apk").readBytes()))
        } finally {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    @Test
    fun coreChecksumEngineNormalizesAlgorithmsAndReportsProgress() {
        val sampleFile = File(tempDir, "sample.bin")
        val payload = Random(2026).nextBytes(256 * 1024 + 19)
        sampleFile.writeBytes(payload)
        val expectedSha256 = sha256Hex(payload)
        val expectedSha512 = MessageDigest.getInstance("SHA-512")
            .digest(payload)
            .joinToString("") { "%02x".format(it) }

        val percents = mutableListOf<Int>()
        val computed = CoreHashUtil.fileHash("SHA-256", sampleFile) { percents += it }
        assertEquals(expectedSha256, computed)
        assertTrue("Expected monotonic progress updates ending at 100", percents.lastOrNull() == 100)

        assertEquals("SHA-256" to expectedSha256, CoreHashUtil.parseChecksumString("sha256:${expectedSha256.uppercase()}".lowercase()))
        assertEquals("SHA-512" to expectedSha512, CoreHashUtil.parseChecksumString("sha512:$expectedSha512"))
        assertEquals(expectedSha256, CompletionAckValidator.extractSha256FromChecksumString("sha256:${expectedSha256.uppercase()}"))
        assertNull(CompletionAckValidator.extractSha256FromChecksumString("SHA-512:$expectedSha512"))
    }

    @Test
    fun initialRoutePropagationRetriesSucceedAfterTransient404And503() = runBlocking {
        HttpDownloaderClient.initialPropagationBackoffMs = longArrayOf(25L, 25L, 25L, 25L)
        val payload = Random(314).nextBytes(512 * 1024 + 9)
        val expectedSha = sha256Hex(payload)
        val token = "tok_retry_1234567890abcdef"
        val probeCount = AtomicInteger(0)
        val ackBodies = CopyOnWriteArrayList<String>()

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 32)
        val port = server.address.port
        val executor = Executors.newFixedThreadPool(16)
        server.executor = executor
        server.createContext("/d/") { ex ->
            val n = probeCount.incrementAndGet()
            // First probeOnce calls GET(0..255) + GET(null) -> attempts 1..2 return 404
            // Second probeOnce calls GET(0..255) + GET(null) -> attempts 3..4 return 503
            // Third probeOnce attempt 5+ succeeds with 206 + metadata
            if (n <= 2) {
                ex.sendResponseHeaders(404, -1)
                ex.close()
                return@createContext
            }
            if (n <= 4) {
                ex.sendResponseHeaders(503, -1)
                ex.close()
                return@createContext
            }
            val rangeHdr = ex.requestHeaders.getFirst("Range")
            var start = 0
            var end = payload.size - 1
            var status = 200
            if (rangeHdr != null && rangeHdr.startsWith("bytes=")) {
                val parts = rangeHdr.removePrefix("bytes=").split("-", limit = 2)
                start = parts[0].toInt()
                end = if (parts.size > 1 && parts[1].isNotEmpty()) minOf(end, parts[1].toInt()) else end
                status = 206
                ex.responseHeaders.add("Content-Range", "bytes $start-$end/${payload.size}")
            }
            val len = end - start + 1
            ex.responseHeaders.add("Accept-Ranges", "bytes")
            ex.responseHeaders.add("X-Jolufa-SHA256", expectedSha)
            ex.responseHeaders.add("X-Jolufa-Ack", "http://127.0.0.1:$port/ack/$token")
            if (ex.requestMethod.equals("HEAD", ignoreCase = true)) {
                ex.responseHeaders.add("Content-Length", len.toString())
                ex.sendResponseHeaders(status, -1)
            } else {
                ex.sendResponseHeaders(status, len.toLong())
                ex.responseBody.use { it.write(payload, start, len) }
            }
            ex.close()
        }
        server.createContext("/ack/") { ex ->
            ackBodies.add(ex.requestBody.readBytes().toString(Charsets.UTF_8))
            val resp = """{"closed":true,"edge_pending":false}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
            ex.close()
        }
        server.start()

        val dm = createDownloadManager(defaultThreads = 8)
        try {
            val outDir = File(tempDir, "out-propagation").apply { mkdirs() }
            val completed = CompletableDeferred<Unit>()
            val collector = launch(Dispatchers.Default) {
                dm.listOfJobsEvents
                    .filter { it is DownloadManagerEvents.OnJobCompleted || it is DownloadManagerEvents.OnJobCanceled }
                    .first().let { event ->
                        if (event is DownloadManagerEvents.OnJobCompleted) completed.complete(Unit)
                        else completed.completeExceptionally((event as DownloadManagerEvents.OnJobCanceled).e)
                    }
            }
            val id = dm.addDownload(
                NewDownloadItemProps(
                    downloadItem = HttpDownloadItem(
                        id = -1,
                        link = "http://127.0.0.1:$port/d/$token/prop.apk",
                        folder = outDir.absolutePath,
                        name = "prop.apk",
                    ),
                    extraConfig = null,
                    onDuplicateStrategy = OnDuplicateStrategy.OverrideDownload,
                    context = EmptyContext,
                )
            )
            dm.resume(id, EmptyContext)
            withTimeout(15_000) { completed.await() }
            collector.cancel()
            assertTrue("Expected >= 5 HTTP requests across transient 404/503 probes + download, got ${probeCount.get()}", probeCount.get() >= 5)
            assertEquals(listOf("""{"sha256":"$expectedSha","size":${payload.size}}"""), ackBodies.toList())
            assertEquals(expectedSha, sha256Hex(File(outDir, "prop.apk").readBytes()))
        } finally {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    @Test
    fun nonRetryable403StopsImmediatelyAndPersistent404IsBounded() = runBlocking {
        HttpDownloaderClient.initialPropagationBackoffMs = longArrayOf(15L, 15L, 15L, 15L)
        val probe403Count = AtomicInteger(0)
        val probe404Count = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 16)
        val port = server.address.port
        val executor = Executors.newFixedThreadPool(4)
        server.executor = executor
        server.createContext("/forbidden") { ex ->
            probe403Count.incrementAndGet()
            ex.sendResponseHeaders(403, -1)
            ex.close()
        }
        server.createContext("/always404") { ex ->
            probe404Count.incrementAndGet()
            ex.sendResponseHeaders(404, -1)
            ex.close()
        }
        server.start()
        try {
            val client = OkHttpHttpDownloaderClient(
                okHttpClient = OkHttpClient.Builder().protocols(listOf(Protocol.HTTP_1_1)).build(),
                customUserAgentProvider = object : UserAgentProvider {
                    override fun getUserAgent(): String? = null
                },
                proxyStrategyProvider = object : ProxyStrategyProvider {
                    override fun getProxyStrategyFor(url: String): ProxyStrategy = ProxyStrategy.Direct
                },
                systemProxySelectorProvider = object : SystemProxySelectorProvider {
                    override fun getSystemProxySelector(): ProxySelector? = null
                },
                autoConfigurableProxyProvider = AutoConfigurableProxyProvider.NoOp(),
            )
            val r403 = client.test(HttpDownloadCredentials(link = "http://127.0.0.1:$port/forbidden"))
            assertEquals(403, r403.statusCode)
            // Single probeOnce (range HEAD + un-ranged HEAD) -> 2 calls, zero propagation retries
            assertEquals(2, probe403Count.get())

            val r404 = client.test(HttpDownloadCredentials(link = "http://127.0.0.1:$port/always404"))
            assertEquals(404, r404.statusCode)
            // 1 initial + 4 bounded retries = 5 probeOnce calls * 2 HEADs = 10 max calls
            assertEquals(10, probe404Count.get())
        } finally {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    private suspend fun createDownloadManager(defaultThreads: Int): DownloadManager {
        val dbDir = File(tempDir, "db").apply { mkdirs() }
        val json = Json {
            encodeDefaults = true
            ignoreUnknownKeys = true
            serializersModule = SerializersModule {
                polymorphic(ir.amirab.downloader.downloaditem.IDownloadItem::class) {
                    subclass(HttpDownloadItem::class, HttpDownloadItem.serializer())
                }
                polymorphic(ir.amirab.downloader.downloaditem.IDownloadCredentials::class) {
                    subclass(HttpDownloadCredentials::class, HttpDownloadCredentials.serializer())
                }
            }
        }
        val fileSaver = TransactionalFileSaver(json)
        val dlListDb = DownloadListFileStorage(File(dbDir, "list").apply { mkdirs() }, fileSaver)
        val partListDb = PartListFileStorage(File(dbDir, "parts").apply { mkdirs() }, fileSaver)
        val settings = DownloadSettings(
            defaultThreadCount = defaultThreads,
            minPartSize = 16 * 1024,
            appendExtensionToIncompleteDownloads = true,
        )
        val okHttp = OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .dispatcher(Dispatcher().apply {
                maxRequests = 128
                maxRequestsPerHost = 128
            })
            .build()
        val client = OkHttpHttpDownloaderClient(
            okHttpClient = okHttp,
            customUserAgentProvider = object : UserAgentProvider {
                override fun getUserAgent(): String? = null
            },
            proxyStrategyProvider = object : ProxyStrategyProvider {
                override fun getProxyStrategyFor(url: String): ProxyStrategy = ProxyStrategy.Direct
            },
            systemProxySelectorProvider = object : SystemProxySelectorProvider {
                override fun getSystemProxySelector(): ProxySelector? = null
            },
            autoConfigurableProxyProvider = AutoConfigurableProxyProvider.NoOp(),
        )
        val registry = DownloaderRegistry().apply {
            add(HttpDownloader(lazy { client }))
        }
        val diskStat = object : IDiskStat {
            override fun getRemainingSpace(path: File): Long = Long.MAX_VALUE
        }
        val dm = DownloadManager(
            dlListDb = dlListDb,
            partListDb = partListDb,
            settings = settings,
            emptyFileCreator = EmptyFileCreator(diskStat) { false },
            downloaderRegistry = registry,
            downloadDataFolder = File(dbDir, "data").apply { mkdirs() },
        )
        dm.boot()
        return dm
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
