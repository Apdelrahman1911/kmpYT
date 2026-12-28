package dev.kmpyt.internal

import dev.kmpyt.YouTubeDownloadProgress
import dev.kmpyt.YouTubeDownloadResult
import dev.kmpyt.extraction.*
import dev.kmpyt.youtube.YouTubeFormatCapabilities
import io.ktor.client.HttpClient
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.ConcurrentHashMap
import java.util.Locale

/** Caller-owned files and resumable checkpoints; no app database, UI, or background scheduler. */
internal class FileDownloadCoordinator(private val processor: FileMediaProcessor, private val client: HttpClient,
    private val platformName: String, private val allowLocalHttp: Boolean = false,
    tuning: dev.kmpyt.ProgressiveDownloadTuning = dev.kmpyt.ProgressiveDownloadTuning.Default,
    private val nowEpochMs: () -> Long = System::currentTimeMillis) {
    private val sectioning = TransferSectioning(tuning.connections, tuning.sectionBytes)
    private val json = Json { ignoreUnknownKeys = true }
    private companion object {
        val activeDestinations = ConcurrentHashMap<String, Boolean>()
        const val MAX_CHECKPOINT_BYTES = 8_000_000
        const val GATE_RETRY_DELAY_MS = 500L
        const val GATE_MAX_BACKOFF_MS = 30_000L
        const val GATE_RETRY_BUDGET_MS = 15_000L
        val SHA256 = Regex("[0-9a-f]{64}")

        fun gateBackoffMs(attempt: Int, remainingMs: Long): Long {
            val factor = 1L shl attempt.coerceIn(0, 30)
            val doubled = if (GATE_RETRY_DELAY_MS > GATE_MAX_BACKOFF_MS / factor) GATE_MAX_BACKOFF_MS else GATE_RETRY_DELAY_MS * factor
            return minOf(doubled, GATE_MAX_BACKOFF_MS, remainingMs)
        }
    }

    suspend fun download(input: PlannedDownload, destinationPath: String,
        onProgress: suspend (YouTubeDownloadProgress) -> Unit): YouTubeDownloadResult = withContext(Dispatchers.IO) {
        require(destinationPath.isNotBlank()) { "Choose a destination file." }
        YouTubeDownloadPolicy.requirePlan(input)
        require(input.credentialRef == null) { "This adapter supports anonymous inspected resources; account credentials are not accepted." }
        YouTubeFormatCapabilities.downloadProblem(input.primary, input.audio, platformName)?.let { error(it) }
        require(listOfNotNull(input.primary.availableAtEpochMs, input.audio?.availableAtEpochMs).all { it >= 0 }) {
            "Invalid source availability timestamp."
        }
        val destination = File(destinationPath).canonicalFile
        val key = destination.path.let { if (System.getProperty("os.name").orEmpty().startsWith("Windows", true)) it.lowercase(Locale.ROOT) else it }
        check(activeDestinations.putIfAbsent(key, true) == null) { "Another download is using this destination." }
        try {
            require(!destination.exists()) { "The destination already exists; choose another file." }
            val parent = requireNotNull(destination.parentFile)
            check(parent.isDirectory || parent.mkdirs()) { "Could not create the destination directory." }
            val directory = File(parent, ".${destination.name}.kmpyt")
            when (checkpointEntry(directory)) {
                CheckpointEntry.Missing -> check(directory.mkdir() || checkpointEntry(directory) == CheckpointEntry.Directory) {
                    "Could not create download checkpoint storage."
                }
                CheckpointEntry.Directory -> Unit
                else -> error("Download checkpoint storage must be an ordinary directory.")
            }
            // Inspect the entire existing tree before even opening the lock for
            // writing. Future/corrupt-schema resets must not follow child links.
            checkpointTree(directory)
            val lock = File(directory, "lock")
            requireCheckpointFileOrMissing(lock)
            val lockFile = RandomAccessFile(lock, "rw")
            val fileLock = try { lockFile.channel.tryLock() } catch (_: Exception) { null }
            if (fileLock == null) { lockFile.close(); error("Another download is using this destination.") }
            var complete = false
            try {
                val digest = MessageDigest.getInstance("SHA-256").digest(json.encodeToString(PlannedDownload.serializer(),
                    input.copy(sabrCheckpoint = null, sabrDiagnostics = emptyList())).encodeToByteArray())
                    .joinToString("") { "%02x".format(it.toInt() and 255) }
                val checkpointFile = File(directory, "checkpoint.json")
                val selectionDigest = progressiveSelectionDigest(input)
                val resourceScopes = if (selectionDigest == null) emptyMap() else TransferPlanning.parts(input).associate {
                    it.key to progressiveResourceScope(it.resource.url, input.mediaId, allowLocalHttp)
                }
                val decoded = runCatching {
                    require(checkpointEntry(checkpointFile) == CheckpointEntry.File && checkpointFile.length() <= MAX_CHECKPOINT_BYTES)
                    json.decodeFromString(FileCheckpoint.serializer(), checkpointFile.readText())
                }.getOrNull()
                val restored = decoded?.takeIf {
                    // Legacy checkpoints have no scoped validator/prefix receipts. They
                    // remain reusable only with the original complete plan digest.
                    when (it.schema) {
                        1 -> it.planDigest == digest
                        2 -> if (selectionDigest == null) it.planDigest == digest
                            else it.selectionDigest == selectionDigest && it.resourceScopes == resourceScopes
                        else -> false
                    }
                }
                if (restored == null) deleteCheckpointTree(directory, keepLock = true)
                var plan = input.copy(sabrCheckpoint = restored?.sabrCheckpoint)
                val strictResume = selectionDigest != null && restored?.schema != 1
                var prefixDigests = restored?.prefixDigests.orEmpty()
                var responseScopes = restored?.responseScopes.orEmpty()
                val expectedParts = if (plan.primary.transport == TransportKind.SABR) emptyMap()
                    else TransferPlanning.parts(plan).associateBy { it.key }
                var states = restored?.parts.orEmpty().mapNotNull { state ->
                    val file = File(directory, state.key)
                    // Only keys authored by TransferPlanning are allowed to name local files.
                    require(Regex("\\d+-\\d+").matches(state.key)) { "Invalid local checkpoint resource key." }
                    if (checkpointEntry(file) != CheckpointEntry.File) null else if (plan.primary.transport == TransportKind.SABR) state
                    else {
                        val expected = requireNotNull(expectedParts[state.key]) { "The checkpoint does not belong to the selected media parts." }.expectedBytes
                        val length = file.length()
                        if (expected != null && (length > expected || state.total != null && state.total != expected ||
                                state.complete && length != expected)) {
                            // A legacy/corrupted completed checkpoint must not skip the exact-size
                            // transport check and publish an incomplete inspected representation.
                            check(file.delete()) { "Could not discard an incompatible media checkpoint." }
                            null
                        } else if (strictResume) {
                            val receipt = prefixDigests[state.key]
                            if (state.bytes <= 0 || length < state.bytes || state.total?.let { it < state.bytes } == true ||
                                strongResumeEtag(state.etag) == null || receipt?.let(SHA256::matches) != true ||
                                responseScopes[state.key]?.let(SHA256::matches) != true) {
                                check(file.delete()) { "Could not discard an unverifiable media checkpoint." }
                                null
                            } else {
                                // Never adopt bytes written after the last committed receipt.
                                if (length > state.bytes) RandomAccessFile(file, "rw").use { it.setLength(state.bytes); it.fd.sync() }
                                if (prefixDigest(file, state.bytes) != receipt) {
                                    check(file.delete()) { "Could not discard a changed private media prefix." }
                                    null
                                } else state.copy(complete = false) // Revalidate complete retained files as well.
                            }
                        } else state.copy(bytes = length, complete = state.complete && length == state.bytes)
                    }
                }
                val active = AtomicReference<HttpURLConnection?>(null)
                suspend fun current(): Boolean { currentCoroutineContext().ensureActive(); return true }
                suspend fun persist(updated: PlannedDownload, parts: List<PartState>, speed: Long, total: Long?) {
                    current()
                    plan = updated; states = parts
                    val temporary = File(directory, "checkpoint.tmp")
                    requireCheckpointFileOrMissing(temporary)
                    requireCheckpointFileOrMissing(checkpointFile)
                    val bytes = json.encodeToString(FileCheckpoint.serializer(),
                        FileCheckpoint(digest, parts, updated.sabrCheckpoint, schema = 2,
                            selectionDigest = selectionDigest, resourceScopes = resourceScopes,
                            prefixDigests = prefixDigests.filterKeys { key -> parts.any { it.key == key && it.bytes > 0 } },
                            responseScopes = responseScopes.filterKeys { key -> parts.any { it.key == key && it.bytes > 0 } })).encodeToByteArray()
                    check(bytes.size <= MAX_CHECKPOINT_BYTES) { "The download checkpoint exceeds its metadata bound." }
                    RandomAccessFile(temporary, "rw").use { it.setLength(0); it.write(bytes); it.fd.sync() }
                    replaceCheckpoint(temporary, checkpointFile)
                    onProgress(YouTubeDownloadProgress(MediaStorageSpace.checkedSum(parts.map { it.bytes }), total, speed))
                }
                val published = File(directory, "published.mp4")
                published.delete()
                coroutineScope {
                    // Cancelling the caller closes a blocking native read immediately.
                    val disconnect = launch(Dispatchers.IO) {
                        try { awaitCancellation() } finally { active.getAndSet(null)?.disconnect() }
                    }
                    try {
                        if (plan.primary.transport == TransportKind.SABR) {
                            SabrFileTransfer(processor, directory, client, allowLocalHttp)
                                .run(plan, published, ::current, ::persist)
                        } else {
                            val expected = MediaStorageSpace.declaredBytes(listOfNotNull(plan.primary, plan.audio))
                            MediaStorageSpace.requireAvailable(directory,
                                expected - minOf(expected, MediaStorageSpace.checkedSum(states.map { it.bytes })))
                            val gateDeadline = listOfNotNull(plan.primary.availableAtEpochMs, plan.audio?.availableAtEpochMs).maxOrNull()
                            var firstAttemptEpochMs: Long? = null
                            TransferCoordinator().run(plan, states, ::current, { part, initial, progress ->
                                val file = File(directory, part.key)
                                var state = initial
                                var attempt = 0
                                var gateAttempt = 0
                                while (true) {
                                    if (firstAttemptEpochMs == null) firstAttemptEpochMs = nowEpochMs()
                                    try {
                                        val result = if (part.resource.rangeStart != null)
                                            RangedFileTransfer(allowLocalHttp, { active.set(it) }).fetch(part, state, file, plan, ::current) { update, speed ->
                                                state = update; progress(update, speed)
                                            }
                                        else {
                                            val result = HttpDownloadTransfer(allowLocalHttp, plan.requestHeaders,
                                                refreshOnExpiry = true, onConnection = { active.set(it) }, sectioning = sectioning).fetch(
                                                FileTransferRequest(part.resource.url, plan, state.total, state.etag, state.lastModified,
                                                    expectedBytes = part.expectedBytes, requireStrongResume = strictResume,
                                                    resumeResponseScope = responseScopes[part.key]),
                                                file, ::current) {
                                                    prefixDigests = if (it.prefixDigest == null) prefixDigests - part.key else prefixDigests + (part.key to it.prefixDigest)
                                                    responseScopes = if (it.responseScope == null) responseScopes - part.key else responseScopes + (part.key to it.responseScope)
                                                    state = PartState(part.key, it.bytes, it.total, it.etag, it.lastModified)
                                                    progress(state, it.speedBytesPerSecond)
                                                }
                                            prefixDigests = if (result.prefixDigest == null) prefixDigests - part.key else prefixDigests + (part.key to result.prefixDigest)
                                            responseScopes = if (result.responseScope == null) responseScopes - part.key else responseScopes + (part.key to result.responseScope)
                                            PartState(part.key, result.bytes, result.total, result.etag, result.lastModified, true)
                                        }
                                        return@run result
                                    } catch (error: IOException) {
                                        val isGateStatus = (error is ExpiredResourceException && error.httpStatus in setOf(401, 403)) ||
                                            (error is RetryableDownloadException && error.httpStatus == 429)
                                        if (isGateStatus && gateDeadline != null) {
                                            val now = nowEpochMs()
                                            val started = firstAttemptEpochMs ?: now
                                            val budgetLimit = if (started > Long.MAX_VALUE - GATE_RETRY_BUDGET_MS) Long.MAX_VALUE
                                                else started + GATE_RETRY_BUDGET_MS
                                            val gateBudgetEnd = minOf(gateDeadline, budgetLimit)
                                            if (now < gateBudgetEnd) {
                                                current()
                                                val remaining = gateBudgetEnd - now
                                                val baseBackoff = gateBackoffMs(gateAttempt, remaining)
                                                val retryAfterMs = if (error is RetryableDownloadException && error.httpStatus == 429)
                                                    error.retryAfterSeconds?.times(1_000L) else null
                                                delay(minOf(maxOf(baseBackoff, retryAfterMs ?: 0L), remaining))
                                                gateAttempt++
                                                continue
                                            }
                                            if (gateAttempt > 0 || started < gateDeadline) throw error
                                        }
                                        if (error is PermanentDownloadException || error is ExpiredResourceException ||
                                            error is InsufficientMediaStorageException || attempt >= 2) throw error
                                        current()
                                        val seconds = (error as? RetryableDownloadException)?.retryAfterSeconds
                                        delay(seconds?.times(1000) ?: (500L shl attempt))
                                        attempt++
                                    }
                                }
                                @Suppress("UNREACHABLE_CODE") error("Transfer did not finish")
                            }) { parts, speed, total -> persist(plan, parts, speed, total) }
                            val parts = TransferPlanning.parts(plan)
                            processor.materialize(plan.primary, plan.audio, { resource, target ->
                                current()
                                val part = parts.singleOrNull { it.resource == resource } ?: error("Unplanned local media resource")
                                val source = File(directory, part.key)
                                // The part stays intact for resume until publication; a link shares
                                // its already-synced bytes, and only a failed link falls back to a copy.
                                val linked = !target.exists() && runCatching { processor.link(source, target) }.getOrDefault(false)
                                if (!linked) {
                                    MediaStorageSpace.requireAvailable(target, source.length())
                                    source.inputStream().use { inputStream -> target.outputStream().use { output ->
                                        MediaStorageSpace.copy(inputStream, output, target) { current() }
                                    } }
                                }
                            }, published)
                        }
                        current()
                        require(!destination.exists()) { "The destination was created by another writer." }
                        check(published.isFile && published.length() > 0 && published.renameTo(destination)) { "Could not publish the complete media file." }
                        complete = true
                        YouTubeDownloadResult(destination.absolutePath, destination.length(),
                            if (input.audio == null && input.primary.segments.isEmpty()) input.primary.mimeType.substringBefore(';')
                            else if (input.primary.role != TrackRole.AUDIO) "video/mp4" else "audio/mp4")
                    } finally {
                        withContext(NonCancellable) { disconnect.cancelAndJoin(); active.getAndSet(null)?.disconnect() }
                    }
                }
            } finally {
                try {
                    // Keep the reusable lock inode and its parent. Deleting them
                    // after unlock (or unlinking a held lock) lets a later process
                    // lock a different inode while an earlier owner still works.
                    if (complete) withContext(NonCancellable) { deleteCheckpointTree(directory, keepLock = true) }
                } finally {
                    try { fileLock.release() } finally { lockFile.close() }
                }
            }
        } finally { activeDestinations.remove(key) }
    }

    @Serializable private data class FileCheckpoint(val planDigest: String, val parts: List<PartState>,
        val sabrCheckpoint: SabrTransferCheckpoint? = null, val schema: Int = 1,
        val selectionDigest: String? = null, val resourceScopes: Map<String, String> = emptyMap(),
        val prefixDigests: Map<String, String> = emptyMap(), val responseScopes: Map<String, String> = emptyMap())
}
