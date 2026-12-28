package dev.kmpyt.jvm

import dev.kmpyt.FileYouTubePlayerProgramStore
import dev.kmpyt.YouTubeClient
import dev.kmpyt.YouTubeDownloader
import dev.kmpyt.YouTubeDownloadProgress
import dev.kmpyt.YouTubeDownloadResult
import dev.kmpyt.extraction.KtorResearchTransport
import dev.kmpyt.extraction.PlannedDownload
import dev.kmpyt.internal.FileDownloadCoordinator
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.compression.ContentEncoding
import io.ktor.client.plugins.HttpTimeout

class JvmYouTubeDownloader(private val httpClient: HttpClient,
    private val ffmpegPath: String? = System.getenv("KMPYT_FFMPEG"),
    private val allowLocalHttp: Boolean = false,
    private val tuning: dev.kmpyt.ProgressiveDownloadTuning = dev.kmpyt.ProgressiveDownloadTuning.Default) : YouTubeDownloader {
    override suspend fun download(plan: PlannedDownload, destinationPath: String,
        onProgress: suspend (YouTubeDownloadProgress) -> Unit): YouTubeDownloadResult {
        val processor = JvmMediaProcessor(ffmpegPath)
        processor.preflight(plan)
        return FileDownloadCoordinator(processor, httpClient, "Desktop", allowLocalHttp, tuning)
            .download(plan, destinationPath, onProgress)
    }
}

/** Node/Chromium and optional FFmpeg are supplied by the host; no executables are bundled. */
fun createJvmYouTubeClient(ffmpegPath: String? = System.getenv("KMPYT_FFMPEG")): YouTubeClient {
    return createJvmYouTubeClient(ffmpegPath, DesktopYouTubeRuntimeOptions())
}

/** Explicit runtime paths avoid application-wide environment/property changes. */
fun createJvmYouTubeClient(ffmpegPath: String? = System.getenv("KMPYT_FFMPEG"),
    runtimeOptions: DesktopYouTubeRuntimeOptions,
    programStore: dev.kmpyt.extraction.YouTubePlayerProgramStore? = null): YouTubeClient {
    val store = programStore ?: FileYouTubePlayerProgramStore(
        java.io.File(runtimeOptions.temporaryDirectory ?: System.getProperty("java.io.tmpdir"), "kmpyt-player-programs"))
    val runtime = DesktopYouTubeJavaScriptRuntime(runtimeOptions)
    val http = HttpClient(CIO) {
        expectSuccess = false
        followRedirects = false
        install(HttpTimeout) { requestTimeoutMillis = 60_000; connectTimeoutMillis = 15_000; socketTimeoutMillis = 20_000 }
        install(ContentEncoding) { gzip(); deflate() }
    }
    return YouTubeClient(KtorResearchTransport(http, maximumBytes = 8_000_000), runtime, JvmYouTubeDownloader(http, ffmpegPath),
        onClose = { try { runtime.close() } finally { http.close() } }, platformName = "JVM",
        programStore = store,
        playbackAdapter = createJvmYouTubeSabrPlaybackAdapter(http,
            java.io.File(runtimeOptions.temporaryDirectory ?: System.getProperty("java.io.tmpdir")).canonicalPath))
}
