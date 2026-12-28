package dev.kmpyt.benchmark

import dev.kmpyt.YouTubeClient
import dev.kmpyt.extraction.*
import dev.kmpyt.jvm.createJvmYouTubeClient
import dev.kmpyt.youtube.YouTubeFormatSelection
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.system.measureTimeMillis

/** Opt-in network benchmark. Set KMPYT_BENCHMARK=true. Rounds: KMPYT_BENCHMARK_ROUNDS (default 2).
 *  Round 1 uses a fresh client (cold in-memory program cache); later rounds reuse one client
 *  after prewarm() (warm). Writes one JSON object per line to
 *  build/reports/benchmark/<git-branch>.jsonl. No URLs or response bodies are recorded. */
class PipelineBenchmarkTest {

    data class Case(val kind: String, val videoId: String)

    private val cases = listOf(
        // MUSIC (standard VOD)
        Case("music", "dQw4w9WgXcQ"), Case("music", "kJQP7kiw5Fk"), Case("music", "fJ9rUzIMcZQ"),
        Case("music", "09R8_2nJYpw"), Case("music", "hTWKbfoz_q4"), Case("music", "pRpeEdMmmQ0"),
        Case("music", "JGwWNGJdvx8"), Case("music", "kXYiU_JCYtU"), Case("music", "RgKAFK5djSk"),
        Case("music", "450p7goxZqI"), Case("music", "9bZkp7q19f0"), Case("music", "OPf0YbXA9OE"),
        // LONG_FORM
        Case("long_form", "aqz-KE-bpKQ"), Case("long_form", "LXb3eBUKz_4"), Case("long_form", "jNQXAC9IVRw"),
        Case("long_form", "eKFTSSKCzWA"), Case("long_form", "2lAe1c4el0Q"), Case("long_form", "n_Dv4JMiwK8"),
        Case("long_form", "60Jm1I_8VJk"), Case("long_form", "YQHsjmQrLcA"), Case("long_form", "fPwpHP0WAk0"),
        Case("long_form", "WkCEj8_7YW0"), Case("long_form", "6_b3eBUKz_4"), Case("long_form", "M7lc1UVf-VE"),
        // SHORTS
        Case("shorts", "iSHsm6zOKz0"), Case("shorts", "eKFTSSKCzWA"), Case("shorts", "aqz-KE-bpKQ"),
        Case("shorts", "dQw4w9WgXcQ"), Case("shorts", "kJQP7kiw5Fk"), Case("shorts", "LXb3eBUKz_4"),
        Case("shorts", "9bZkp7q19f0"), Case("shorts", "OPf0YbXA9OE"),
        // LIVE
        Case("live", "5qap5a6iwtg"), Case("live", "jfKfPfyJRdk"), Case("live", "DWcJFNfaw3c"),
        Case("live", "21x5lGlDOfg"), Case("live", "M7lc1UVf-VE"), Case("live", "LXb3eBUKz_4"),
        // RESTRICTED / UNAVAILABLE
        Case("restricted", "eBG-_pP71XE"), Case("restricted", "mwdB7kM3y1g"), Case("restricted", "LXb3eBUKz_4"),
        Case("restricted", "dQw4w9WgXcQ"), Case("restricted", "wI-Bc-mcU8I"), Case("restricted", "jNQXAC9IVRw"),
        // MULTI_AUDIO (videos likely to expose original/dubbed/DRC variants)
        Case("multi_audio", "kJQP7kiw5Fk"), Case("multi_audio", "RgKAFK5djSk"), Case("multi_audio", "9bZkp7q19f0"),
        Case("multi_audio", "JGwWNGJdvx8"), Case("multi_audio", "kXYiU_JCYtU"), Case("multi_audio", "OPf0YbXA9OE"),
        // MANIFEST (live/lofi + older catalogue, expect HLS/DASH pointers)
        Case("manifest", "5qap5a6iwtg"), Case("manifest", "jfKfPfyJRdk"), Case("manifest", "aqz-KE-bpKQ"),
        Case("manifest", "jNQXAC9IVRw"), Case("manifest", "M7lc1UVf-VE"), Case("manifest", "DWcJFNfaw3c"),
    )

    @Test fun benchmarkPipeline(): Unit = runBlocking {
        assumeTrue("Set KMPYT_BENCHMARK=true for the network benchmark.", System.getenv("KMPYT_BENCHMARK") == "true")
        val rounds = (System.getenv("KMPYT_BENCHMARK_ROUNDS")?.toIntOrNull() ?: 2).coerceIn(1, 5)
        val branch = System.getenv("KMPYT_BENCHMARK_BRANCH")?.ifBlank { "unknown" } ?: "unknown"
        val out = File("build/reports/benchmark/$branch.jsonl").apply { parentFile.mkdirs() }
        val unique = cases.distinctBy { it.kind to it.videoId }
        var client: YouTubeClient? = null
        try {
            for (round in 1..rounds) {
                val warm = round > 1
                if (!warm) { client?.close(); client = createJvmYouTubeClient() }
                val c = client!!
                if (warm) try { c.prewarm() } catch (_: Exception) {}
                for (case in unique) {
                    val row = measureCase(c, case, round, warm)
                    out.appendText(Json.encodeToString(JsonObject.serializer(), row) + "\n")
                    delay(150)
                }
            }
        } finally { client?.close() }
    }

    private suspend fun measureCase(c: YouTubeClient, case: Case, round: Int, warm: Boolean): JsonObject {
        val url = "https://www.youtube.com/watch?v=${case.videoId}"
        val t0 = System.currentTimeMillis()
        var inspectMs = -1L; var audioMs = -1L; var planMs = -1L
        var error = ""; var selectable = 0; var transports = JsonObject(emptyMap<String, JsonElement>())
        var clientRequests = 0; var declaredWaitMs: Long? = null; var durationMs: Long? = null
        var audioTracks = 0; var originalAudio = 0; var diagnostics = JsonArray(emptyList())
        var selectionTransport = ""; var selectionId = ""; var hasHls = false; var hasDash = false; var hasSabr = false
        try {
            inspectMs = measureTimeMillis {
                val report = withTimeout(90_000) { c.inspect(url) }
                val media = report.media.firstOrNull { it.id == case.videoId }
                if (media != null) {
                    selectable = media.representations.count(Representation::selectable)
                    transports = buildJsonObject { media.representations.groupingBy { it.transport.name }.eachCount().forEach { (k, v) -> put(k, v) } }
                    clientRequests = report.requestPlan.count { it.stage == "youtube-player-client" }
                    declaredWaitMs = media.representations.mapNotNull { it.availableAtEpochMs }.maxOrNull()?.minus(t0)
                    durationMs = media.durationMs
                    audioTracks = media.representations.count { it.role == TrackRole.AUDIO }
                    originalAudio = media.representations.count {
                        it.role == TrackRole.AUDIO && it.audioProvenance == AudioTrackProvenance.ORIGINAL }
                    hasHls = media.representations.any { it.transport == TransportKind.HLS }
                    hasDash = media.representations.any { it.transport == TransportKind.DASH }
                    hasSabr = media.representations.any { it.transport == TransportKind.SABR }
                    val sel = runCatching { c.select(report, audioOnly = true) }.getOrNull()
                    if (sel != null) {
                        val rep = media.representations.firstOrNull { it.id == sel.primaryId }
                        selectionTransport = rep?.transport?.name ?: ""; selectionId = sel.primaryId
                        planMs = measureTimeMillis { runCatching { c.playbackPlan(report, sel) } }
                    }
                }
                diagnostics = JsonArray(report.diagnostics.map { JsonPrimitive(it.code) })
            }
            audioMs = measureTimeMillis {
                val report = withTimeout(90_000) { c.inspectAudio(url) }
                val media = report.media.firstOrNull { it.id == case.videoId }
                if (media != null) audioTracks = maxOf(audioTracks, media.representations.count { it.role == TrackRole.AUDIO })
            }
        } catch (e: Exception) { error = e.javaClass.simpleName }
        return buildJsonObject {
            put("round", round); put("warm", warm); put("kind", case.kind); put("videoId", case.videoId)
            put("inspectMs", inspectMs); put("audioInspectMs", audioMs); put("planMs", planMs)
            put("totalMs", System.currentTimeMillis() - t0); put("error", error)
            put("selectable", selectable); put("transports", transports)
            put("clientRequests", clientRequests); if (declaredWaitMs != null) put("declaredWaitMs", declaredWaitMs) else put("declaredWaitMs", JsonNull)
            if (durationMs != null) put("durationMs", durationMs) else put("durationMs", JsonNull); put("audioTracks", audioTracks)
            put("originalAudio", originalAudio); put("diagnostics", diagnostics)
            put("selectionTransport", selectionTransport); put("selectionId", selectionId)
            put("hasHls", hasHls); put("hasDash", hasDash); put("hasSabr", hasSabr)
        }
    }
}
