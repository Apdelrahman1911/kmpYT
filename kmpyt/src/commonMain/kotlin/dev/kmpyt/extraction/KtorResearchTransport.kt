package dev.kmpyt.extraction

import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.utils.io.*

/** Shared bounded HTTP transport; native code supplies only its engine and origin-bound session headers. */
class KtorResearchTransport(private val client: HttpClient, private val maximumBytes: Int = EmbeddedData.MAX_BODY,
    private val sessionHeaders: (ResearchRequest) -> Map<String,String> = { emptyMap() }) : ResearchTransport {
    override suspend fun execute(request: ResearchRequest): ResearchResponse {
        ResearchAccess.origin(request.url)
        require(request.method == "GET" || request.method == "POST" || request.method == "HEAD") { "Unsupported research request method" }
        require(maximumBytes in 1..8_000_000) { "Invalid response byte limit" }
        val headers = sessionHeaders(request)
        // The response block calls Ktor's streaming path (skipSaveBody). A plain
        // request() can buffer the entire body before this transport sees headers.
        return client.prepareRequest(request.url) {
            method = HttpMethod.parse(request.method)
            header("User-Agent", "kmpYT-Research/1.0")
            (request.headers + headers).forEach { (key,value) -> header(key,value) }
            request.body?.let { setBody(it) }
        }.execute { response ->
            require(request.method=="HEAD" || (response.headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: 0) <= maximumBytes) { "Response exceeds the research byte limit" }
            val channel = response.bodyAsChannel()
            var bytes = ByteArray(minOf(8192, maximumBytes))
            var size = 0
            try {
                while (true) {
                    if (size == maximumBytes) {
                        val probe = ByteArray(1)
                        val extra = channel.readAvailable(probe, 0, 1)
                        if (extra < 0) break
                        require(extra == 0) { "Response exceeds the research byte limit" }
                        continue
                    }
                    if (size == bytes.size) {
                        bytes = bytes.copyOf(minOf(maximumBytes, bytes.size * 2))
                    }
                    val n = channel.readAvailable(bytes, size, bytes.size - size)
                    if (n < 0) break
                    size += n
                }
            } finally { channel.cancel() }
            ResearchResponse(response.call.request.url.toString(), response.status.value, bytes.decodeToString(0, size), response.headers.entries().associate { it.key.lowercase() to it.value.joinToString(",") })
        }
    }
}
