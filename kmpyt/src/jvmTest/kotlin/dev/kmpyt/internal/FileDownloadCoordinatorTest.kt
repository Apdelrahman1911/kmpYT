package dev.kmpyt.internal

import dev.kmpyt.extraction.PlannedDownload
import dev.kmpyt.extraction.Representation
import dev.kmpyt.extraction.TrackRole
import dev.kmpyt.jvm.JvmMediaProcessor
import dev.kmpyt.testfixtures.loopbackUrl
import dev.kmpyt.testfixtures.startLoopback
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import java.io.File
import java.nio.file.Files
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Real loopback HTTP and file coordinator tests for optimistic gate retry. */
class FileDownloadCoordinatorTest {
    private val body = requireNotNull(javaClass.getResourceAsStream("/research/audio.m4a")).use { it.readBytes() }

    private fun plan(server: MockWebServer, availableAtEpochMs: Long? = null): PlannedDownload =
        PlannedDownload(
            Representation(
                id = "140",
                url = server.loopbackUrl("/audio.m4a").toString(),
                role = TrackRole.AUDIO,
                mimeType = "audio/mp4",
                codecs = "mp4a.40.2",
                sizeBytes = body.size.toLong(),
                availableAtEpochMs = availableAtEpochMs,
            ),
            inspectionUrl = "https://www.youtube.com/watch?v=ABCDEFGHIJK",
            mediaId = "ABCDEFGHIJK",
        )

    private fun okResponse(): MockResponse =
        MockResponse().setResponseCode(200).setHeader("Content-Type", "audio/mp4").setBody(Buffer().write(body))

    @Test fun progressiveDownloadRetriesSameUrlOn403BeforeDeadlineAndSucceeds(): Unit = runBlocking {
        val directory = Files.createTempDirectory("kmpyt-gate-retry-ok-").toFile()
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(403))
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(429))
        server.enqueue(okResponse())
        server.startLoopback()
        val http = HttpClient(CIO)
        try {
            val deadline = System.currentTimeMillis() + 5_000
            val output = File(directory, "audio.m4a")
            val coordinator = FileDownloadCoordinator(JvmMediaProcessor(null), http, "Desktop", allowLocalHttp = true)
            val result = coordinator.download(plan(server, deadline), output.path) {}
            assertEquals(output.canonicalPath, result.destinationPath)
            assertContentEquals(body, output.readBytes())
            assertEquals(4, server.requestCount)
            val paths = List(4) { server.takeRequest().path }
            assertEquals(listOf("/audio.m4a", "/audio.m4a", "/audio.m4a", "/audio.m4a"), paths)
        } finally {
            http.close(); server.shutdown(); directory.deleteRecursively()
        }
    }

    @Test fun progressiveDownloadDoesNotSleepUpfrontWhenDeadlineExists(): Unit = runBlocking {
        val directory = Files.createTempDirectory("kmpyt-gate-no-sleep-").toFile()
        val server = MockWebServer()
        server.enqueue(okResponse())
        server.startLoopback()
        val http = HttpClient(CIO)
        try {
            val started = TimeSource.Monotonic.markNow()
            val deadline = System.currentTimeMillis() + 5_000
            val output = File(directory, "audio.m4a")
            val coordinator = FileDownloadCoordinator(JvmMediaProcessor(null), http, "Desktop", allowLocalHttp = true)
            coordinator.download(plan(server, deadline), output.path) {}
            assertTrue(started.elapsedNow() < 1.seconds, "Expected immediate progressive GET without 5s upfront sleep")
            assertEquals(1, server.requestCount)
            assertContentEquals(body, output.readBytes())
        } finally {
            http.close(); server.shutdown(); directory.deleteRecursively()
        }
    }

    @Test fun progressiveDownloadFailsOn403AfterDeadlineAndWithoutDeadline(): Unit = runBlocking {
        val directory = Files.createTempDirectory("kmpyt-gate-retry-fail-").toFile()
        val server = MockWebServer()
        repeat(5) { server.enqueue(MockResponse().setResponseCode(403)) }
        server.startLoopback()
        val http = HttpClient(CIO)
        try {
            val coordinator = FileDownloadCoordinator(JvmMediaProcessor(null), http, "Desktop", allowLocalHttp = true)
            val deadline = System.currentTimeMillis() + 250
            assertFailsWith<ExpiredResourceException> {
                coordinator.download(plan(server, deadline), File(directory, "after-deadline.m4a").path) {}
            }
            val requestsWithDeadline = server.requestCount
            assertTrue(requestsWithDeadline >= 2, "Expected at least one retry before deadline expired")

            assertFailsWith<ExpiredResourceException> {
                coordinator.download(plan(server, availableAtEpochMs = null), File(directory, "no-deadline.m4a").path) {}
            }
            assertEquals(requestsWithDeadline + 1, server.requestCount, "Without deadline, 403 must stay single-attempt")
        } finally {
            http.close(); server.shutdown(); directory.deleteRecursively()
        }
    }

    @Test fun progressiveDownloadKeepsRetryableHandlingFor5xxAnd408(): Unit = runBlocking {
        val directory = Files.createTempDirectory("kmpyt-gate-5xx-").toFile()
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(408))
        server.enqueue(okResponse())
        server.startLoopback()
        val http = HttpClient(CIO)
        try {
            val output = File(directory, "retryable.m4a")
            val coordinator = FileDownloadCoordinator(JvmMediaProcessor(null), http, "Desktop", allowLocalHttp = true)
            coordinator.download(plan(server, availableAtEpochMs = null), output.path) {}
            assertEquals(3, server.requestCount)
            assertContentEquals(body, output.readBytes())
        } finally {
            http.close(); server.shutdown(); directory.deleteRecursively()
        }
    }

    @Test fun progressiveDownloadCapsGateRetryBudgetAt15SecondsWhenDeadlineIsFartherOut(): Unit = runBlocking {
        val directory = Files.createTempDirectory("kmpyt-gate-budget-").toFile()
        val server = MockWebServer()
        repeat(4) { server.enqueue(MockResponse().setResponseCode(403)) }
        server.startLoopback()
        val http = HttpClient(CIO)
        try {
            val times = ArrayDeque(listOf(10_000L, 10_000L, 25_000L))
            val coordinator = FileDownloadCoordinator(
                JvmMediaProcessor(null), http, "Desktop", allowLocalHttp = true,
                nowEpochMs = { if (times.size > 1) times.removeFirst() else times.first() },
            )
            val started = TimeSource.Monotonic.markNow()
            val failure = assertFailsWith<ExpiredResourceException> {
                coordinator.download(plan(server, availableAtEpochMs = 310_000L), File(directory, "budget-cap.m4a").path) {}
            }
            assertEquals(403, failure.httpStatus)
            assertEquals(2, server.requestCount)
            assertTrue(started.elapsedNow() < 2.seconds, "Expected failure right at the 15s budget cap instead of waiting until 300s deadline")
        } finally {
            http.close(); server.shutdown(); directory.deleteRecursively()
        }
    }

    @Test fun progressiveDownloadOn429HonorsRetryAfterAndNeverWaitsPastBudget(): Unit = runBlocking {
        val directory = Files.createTempDirectory("kmpyt-gate-429-").toFile()
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "1"))
        server.enqueue(okResponse())
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "60"))
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "60"))
        server.startLoopback()
        val http = HttpClient(CIO)
        try {
            val coordinator = FileDownloadCoordinator(JvmMediaProcessor(null), http, "Desktop", allowLocalHttp = true)

            val firstStarted = TimeSource.Monotonic.markNow()
            val output = File(directory, "retry-after-ok.m4a")
            coordinator.download(plan(server, availableAtEpochMs = System.currentTimeMillis() + 5_000L), output.path) {}
            assertTrue(firstStarted.elapsedNow().inWholeMilliseconds >= 900L,
                "Expected 429 Retry-After: 1 to wait longer than initial 500ms gate backoff")
            assertContentEquals(body, output.readBytes())
            assertEquals(2, server.requestCount)

            val secondStarted = TimeSource.Monotonic.markNow()
            val failure = assertFailsWith<RetryableDownloadException> {
                coordinator.download(
                    plan(server, availableAtEpochMs = System.currentTimeMillis() + 400L),
                    File(directory, "retry-after-capped.m4a").path,
                ) {}
            }
            assertEquals(429, failure.httpStatus)
            assertTrue(secondStarted.elapsedNow() < 2.seconds,
                "Expected 429 Retry-After: 60 to be clamped to the remaining gate budget")
            assertEquals(4, server.requestCount)
        } finally {
            http.close(); server.shutdown(); directory.deleteRecursively()
        }
    }
}
