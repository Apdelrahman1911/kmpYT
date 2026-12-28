package dev.kmpyt.internal

import dev.kmpyt.extraction.PlannedDownload
import dev.kmpyt.UrlPolicy
import dev.kmpyt.downloads.DownloadProtocol
import dev.kmpyt.extraction.YouTubeDownloadPolicy

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

internal class StaleDownloadException : IOException("Download operation was superseded.")
internal class PermanentDownloadException(message: String) : IOException(message)
internal class RetryableDownloadException(message: String, val retryAfterSeconds: Long? = null, val httpStatus: Int? = null) : IOException(message)
internal class ExpiredResourceException(val httpStatus: Int? = null) : IOException("Authorized media resource expired")

internal data class FileTransferRequest(
    val url: String,
    val transferPlan: PlannedDownload,
    val totalBytes: Long? = null,
    val etag: String? = null,
    val lastModified: String? = null,
    /** Exact inspected length, kept separate from a previous response/checkpoint's total. */
    val expectedBytes: Long? = null,
    val requireStrongResume: Boolean = false,
    val resumeResponseScope: String? = null,
)

internal data class TransferProgress(
    val bytes: Long,
    val total: Long?,
    val speedBytesPerSecond: Long,
    val etag: String?,
    val lastModified: String?,
    val prefixDigest: String? = null,
    val responseScope: String? = null,
)

internal data class TransferOutcome(val bytes: Long, val total: Long?, val etag: String?, val lastModified: String?,
    val prefixDigest: String? = null, val responseScope: String? = null)

/** Both complete files and explicit byte ranges must contain the requested unencoded media. */
internal fun requireMediaResponse(connection: HttpURLConnection) {
    val contentType = connection.contentType?.substringBefore(';')?.trim()?.lowercase()
    if (contentType != null && (contentType.startsWith("text/") || contentType.contains("json") ||
            contentType.contains("xml") || contentType.contains("mpegurl"))) {
        throw PermanentDownloadException("This URL returned a page or streaming manifest instead of a downloadable media file.")
    }
    if (!contentType.isNullOrBlank() && !contentType.startsWith("audio/") && !contentType.startsWith("video/") &&
        contentType !in setOf("application/ogg", "application/mp4", "application/octet-stream", "binary/octet-stream")) {
        throw PermanentDownloadException("This URL did not return a supported audio or video file.")
    }
    val encoding = connection.getHeaderField("Content-Encoding")
    if (!encoding.isNullOrBlank() && !encoding.trim().equals("identity", true)) {
        throw PermanentDownloadException("Server returned a compressed representation that cannot be resumed safely.")
    }
}

internal fun mediaContentLength(connection: HttpURLConnection): Long? {
    val header = connection.getHeaderField("Content-Length") ?: return null
    return header.trim().toLongOrNull()?.takeIf { it >= 0 }
        ?: throw PermanentDownloadException("The media server returned an invalid Content-Length.")
}

/** Progressive direct media transport. No HTML extraction, accounts, cookies or DRM processing. */
internal class HttpDownloadTransfer(
    private val allowLocalHttp: Boolean,
    private val requestHeaders: Map<String, String> = emptyMap(),
    private val refreshOnExpiry: Boolean = false,
    private val maximumBytes: Long? = null,
    private val sessionOrigin: String? = null,
    private val onConnection: (HttpURLConnection?) -> Unit = {},
    /** Bounded-range sectioning for strictly resumable progressive objects; see [TransferSectioning]. */
    private val sectioning: TransferSectioning = TransferSectioning.Default,
) {
    suspend fun fetch(
        task: FileTransferRequest,
        partial: File,
        isCurrent: suspend () -> Boolean,
        onProgress: suspend (TransferProgress) -> Unit,
    ): TransferOutcome = withContext(Dispatchers.IO) {
        YouTubeDownloadPolicy.requirePlan(task.transferPlan)
        suspend fun checkCurrent() {
            currentCoroutineContext().ensureActive()
            if (!isCurrent()) throw StaleDownloadException()
        }
        require(task.totalBytes == null || task.totalBytes >= 0) { "Invalid stored media size" }
        require(task.expectedBytes == null || task.expectedBytes >= 0) { "Invalid inspected media size" }
        partial.parentFile?.mkdirs()
        var offset = partial.takeIf { it.exists() }?.length() ?: 0L
        require(maximumBytes == null || maximumBytes > 0) { "Invalid explicit transfer byte budget" }
        if(maximumBytes!=null && offset>maximumBytes) throw PermanentDownloadException("Cached media exceeds the research byte budget")
        var storedEtag = task.etag
        var storedModified = task.lastModified
        if (offset > 0 && DownloadProtocol.strongValidator(storedEtag, storedModified) == null) offset = 0
        if (offset > 0 && task.requireStrongResume && strongResumeEtag(storedEtag) == null) offset = 0
        var restarted = false
        // Sections need exact receipts and a strong validator; a server that ignores a section
        // range permanently switches this transfer back to one full-extent request.
        var sectioned = task.requireStrongResume
        var resumeScope = task.resumeResponseScope
        suspend fun restart(reason: String) {
            if (restarted) throw PermanentDownloadException(reason)
            checkCurrent()
            RandomAccessFile(partial, "rw").use { it.setLength(0) }
            offset = 0
            storedEtag = null
            storedModified = null
            restarted = true
        }
        while (true) {
            checkCurrent()
            val opened = open(task.url, offset, storedEtag, storedModified, ::checkCurrent,
                task.transferPlan.inspectionUrl, task.transferPlan.mediaId, task.expectedBytes, sectioned)
            val connection = opened.connection
            try {
                val status = connection.responseCode
                if (refreshOnExpiry && status in listOf(401, 403, 410)) throw ExpiredResourceException(status)
                if (DownloadProtocol.isRetryableStatus(status)) {
                    throw RetryableDownloadException("Server returned HTTP $status.", DownloadProtocol.retryAfterSeconds(connection.getHeaderField("Retry-After")), status)
                }
                val etag = connection.getHeaderField("ETag")
                val modified = connection.getHeaderField("Last-Modified")
                val responseScope = if (task.requireStrongResume)
                    progressiveResourceScope(connection.url.toExternalForm(), task.transferPlan.mediaId, allowLocalHttp) else null
                if (task.requireStrongResume && offset > 0 && status in setOf(206, 416) &&
                    (strongResumeEtag(etag) == null || strongResumeEtag(etag) != strongResumeEtag(storedEtag) ||
                        responseScope != resumeScope)) {
                    restart("The refreshed resource has no matching strong, source-scoped validator.")
                    continue
                }
                val length = mediaContentLength(connection)
                val plan = DownloadProtocol.plan(offset, status, connection.getHeaderField("Content-Range"), length, storedEtag, storedModified, etag, modified)
                when (plan) {
                    is DownloadProtocol.ResponsePlan.Reject -> throw PermanentDownloadException(plan.reason)
                    is DownloadProtocol.ResponsePlan.Restart -> {
                        restart(plan.reason)
                        continue
                    }
                    DownloadProtocol.ResponsePlan.AlreadyComplete -> {
                        if (task.expectedBytes != null && task.expectedBytes != offset) {
                            throw PermanentDownloadException("The completed range conflicts with the inspected media size. Inspect the source again.")
                        }
                        if (task.totalBytes != null && task.totalBytes != offset) {
                            restart("The server's completed range conflicts with the known media size.")
                            continue
                        }
                        checkCurrent()
                        return@withContext TransferOutcome(offset, offset, etag ?: storedEtag, modified ?: storedModified,
                            prefixDigest = if (task.requireStrongResume) prefixDigest(partial, offset) else null, responseScope = responseScope)
                    }
                    is DownloadProtocol.ResponsePlan.Transfer -> {
                        val oldStrongEtag = DownloadProtocol.strongValidator(task.etag, null)
                        val newStrongEtag = DownloadProtocol.strongValidator(etag, null)
                        val replacedEntity = status == 200 && oldStrongEtag != null && newStrongEtag != null &&
                            oldStrongEtag != newStrongEtag
                        // A confirmed replacement cannot inherit the previous entity's size.
                        // Inspection bounds remain exact, even when the server changes validators.
                        val knownTotal = task.expectedBytes ?: task.totalBytes.takeUnless { replacedEntity }
                        if (task.expectedBytes != null && plan.total != null && plan.total != task.expectedBytes) {
                            throw PermanentDownloadException("The response length conflicts with the inspected media size. Inspect the source again.")
                        }
                        if (plan.append && knownTotal != null && plan.total != null && plan.total != knownTotal) {
                            restart("The remote file size changed; restarting safely.")
                            continue
                        }
                        // Chunked full responses and ranges can omit the object size. Preserve
                        // the inspected/checkpoint total so EOF cannot certify a short prefix.
                        val total = plan.total ?: knownTotal
                        if (status == 206 && task.requireStrongResume && total != null &&
                            DownloadProtocol.parseContentRange(connection.getHeaderField("Content-Range"))?.last != (opened.requestedEnd ?: total - 1)) {
                            throw PermanentDownloadException("The resumed response does not cover the exact remaining media range.")
                        }
                        if (status == 206 && total == null) {
                            // EOF cannot prove that an unknown-size partial is the whole file.
                            // Retry once without Range and require an unambiguous response.
                            restart("The media server did not provide a verifiable complete file.")
                            continue
                        }
                        requireMediaResponse(connection)
                        checkCurrent()
                        var bytes = plan.offset
                        val effectiveEtag = etag ?: storedEtag.takeIf { plan.append }
                        val effectiveModified = modified ?: storedModified.takeIf { plan.append }
                        val prefix = if (task.requireStrongResume) MessageDigest.getInstance("SHA-256").also {
                            if (plan.append) updateResumeDigest(it, partial, bytes)
                        } else null
                        onProgress(TransferProgress(bytes, total, 0, effectiveEtag, effectiveModified, prefix?.resumeSnapshot(), responseScope))
                        val sectionEnd = if (status == 206 && total != null && opened.requestedEnd != null &&
                            opened.requestedEnd < total - 1) opened.requestedEnd else null
                        if (sectionEnd != null && total != null) {
                            if (maximumBytes != null && total > maximumBytes) throw PermanentDownloadException("Media exceeds the explicitly configured byte budget.")
                            RandomAccessFile(partial, "rw").use { it.setLength(bytes) }
                            MediaStorageSpace.requireAvailable(partial, total - bytes)
                            val origin = connection.url.toExternalForm()
                            try {
                                return@withContext SectionedProgressiveTransfer(sectioning) { start, end, validator ->
                                    open(origin, start, validator, null, ::checkCurrent, task.transferPlan.inspectionUrl,
                                        task.transferPlan.mediaId, task.expectedBytes, sectioned = false, explicitEnd = end).connection
                                }.run(connection, bytes, sectionEnd, total, effectiveEtag, effectiveModified, responseScope,
                                    partial, prefix, ::checkCurrent, onProgress)
                            } catch (unsupported: SectionRangeUnsupportedException) {
                                sectioned = false
                                offset = unsupported.committedBytes
                                storedEtag = effectiveEtag
                                storedModified = effectiveModified
                                resumeScope = responseScope
                                continue
                            }
                        }
                        val started = System.nanoTime()
                        var lastReport = started
                        var lastBytes = bytes
                        var speed = 0L
                        RandomAccessFile(partial, "rw").use { destination ->
                            if (!plan.append) destination.setLength(0)
                            total?.let {
                                if (it < bytes) throw PermanentDownloadException("Stored media exceeds the declared source size.")
                                if (maximumBytes != null && it > maximumBytes) throw PermanentDownloadException("Media exceeds the explicitly configured byte budget.")
                                MediaStorageSpace.requireAvailable(partial, it - bytes)
                            }
                            destination.seek(bytes)
                            val capacity = MediaStorageSpace.monitor(partial)
                            connection.inputStream.use { source ->
                                val buffer = ByteArray(64 * 1024)
                                while (true) {
                                    checkCurrent()
                                    val count = source.read(buffer)
                                    if (count < 0) break
                                    if (count == 0) continue
                                    checkCurrent()
                                    if (count.toLong() > Long.MAX_VALUE - bytes) throw PermanentDownloadException("Media byte totals overflow supported file offsets.")
                                    if (maximumBytes != null && count.toLong() > maximumBytes - bytes) throw PermanentDownloadException("Media exceeds the explicitly configured byte budget.")
                                    if (total != null && count.toLong() > total - bytes) throw PermanentDownloadException("Server sent more bytes than the declared media size.")
                                    capacity.requireForWrite(count.toLong())
                                    try {
                                        destination.write(buffer, 0, count)
                                    } catch (error: IOException) {
                                        throw PermanentDownloadException("Could not write the media file. Check free storage and try again.")
                                    }
                                    bytes += count
                                    prefix?.update(buffer, 0, count)
                                    val now = System.nanoTime()
                                    if (lastBytes == plan.offset || now - lastReport >= 400_000_000L) {
                                        val elapsed = (now - lastReport).coerceAtLeast(1)
                                        speed = ((bytes - lastBytes).toDouble() * 1_000_000_000.0 / elapsed).toLong()
                                        if (prefix != null) destination.fd.sync()
                                        onProgress(TransferProgress(bytes, total, speed, effectiveEtag, effectiveModified, prefix?.resumeSnapshot(), responseScope))
                                        lastBytes = bytes
                                        lastReport = now
                                    }
                                }
                            }
                            destination.fd.sync()
                        }
                        checkCurrent()
                        if (bytes == 0L) throw PermanentDownloadException("The server returned an empty media file.")
                        val committedDigest = prefix?.digest()?.resumeHex()
                        onProgress(TransferProgress(bytes, total ?: bytes, speed, effectiveEtag, effectiveModified, committedDigest, responseScope))
                        if (total != null && bytes != total) {
                            throw RetryableDownloadException("Connection ended before the complete media file arrived.")
                        }
                        return@withContext TransferOutcome(bytes, total ?: bytes, effectiveEtag, effectiveModified, committedDigest, responseScope)
                    }
                }
            } finally {
                connection.disconnect()
                onConnection(null)
            }
        }
        @Suppress("UNREACHABLE_CODE")
        error("Transfer loop finished unexpectedly")
    }

    private suspend fun open(
        input: String, offset: Long, etag: String?, lastModified: String?, checkCurrent: suspend () -> Unit,
        inspectionUrl: String? = null, mediaId: String? = null, expectedBytes: Long? = null,
        sectioned: Boolean = false, explicitEnd: Long? = null,
    ): OpenedRange {
        var url = input
        repeat(6) { redirect ->
            checkCurrent()
            UrlPolicy.validate(url, allowLocalHttp)?.let { throw PermanentDownloadException(it) }
            // Re-evaluate each concrete destination before opening a connection.
            // A generic/local task cannot acquire approved-video identity by redirect.
            YouTubeDownloadPolicy.requireResource(url, inspectionUrl, mediaId)
            // Session isolation is independent of download policy. Anonymous requests may
            // follow a CDN redirect, but protected headers cannot leave their saved origin.
            sessionOrigin?.let { dev.kmpyt.extraction.ResearchAccess.requireSessionOrigin(url, it) }
            val connection = URL(url).openConnection() as? HttpURLConnection
                ?: throw PermanentDownloadException("Only HTTPS media URLs are supported.")
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 15_000
            connection.readTimeout = 15_000
            connection.requestMethod = "GET"
            connection.setRequestProperty("Accept-Encoding", "identity")
            connection.setRequestProperty("User-Agent", "kmpYT/1.0")
            // A caller-defined header may contain a nonstandard secret. CDN redirects
            // remain possible anonymously, without forwarding the original origin's map.
            if (dev.kmpyt.extraction.ResearchAccess.origin(url) == dev.kmpyt.extraction.ResearchAccess.origin(input))
                requestHeaders.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            val objectEnd = sectioning.objectEnd(url, offset, expectedBytes, allowLocalHttp)
            val rangeEnd = explicitEnd ?: objectEnd?.let { if (sectioned) sectioning.sectionEnd(offset, it) else it }
            if (offset > 0 || rangeEnd != null) {
                connection.setRequestProperty("Range", "bytes=$offset-${rangeEnd ?: ""}")
                if (offset > 0) DownloadProtocol.strongValidator(etag, lastModified)?.let {
                    connection.setRequestProperty("If-Range", it)
                }
            }
            val response = try {
                onConnection(connection)
                checkCurrent()
                connection.responseCode
            } catch (error: Throwable) {
                connection.disconnect()
                onConnection(null)
                throw error
            }
            if (response !in listOf(301, 302, 303, 307, 308)) return OpenedRange(connection, rangeEnd)
            val location = connection.getHeaderField("Location")
            connection.disconnect()
            onConnection(null)
            if (location.isNullOrBlank() || redirect == 5) throw PermanentDownloadException("The media server returned too many or invalid redirects.")
            val destination = URL(URL(url), location)
            if (URL(url).protocol.equals("https", true) && !destination.protocol.equals("https", true))
                throw PermanentDownloadException("A media redirect cannot downgrade HTTPS.")
            url = destination.toExternalForm()
        }
        throw PermanentDownloadException("Could not resolve the media URL.")
    }
}
