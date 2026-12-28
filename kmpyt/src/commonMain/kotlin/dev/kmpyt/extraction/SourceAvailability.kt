package dev.kmpyt.extraction

import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/** Source-declared pre-playback timing; it does not supply credentials or fetch advertising media. */
internal object SourceAvailability {
    const val MAX_WAIT_MS = 300_000L

    fun waitMillis(player: JsonObject): Long = 0L

    @OptIn(ExperimentalTime::class)
    suspend fun await(plan: PlannedDownload, nowEpochMs: () -> Long = { Clock.System.now().toEpochMilliseconds() }) {
        val deadlines = listOfNotNull(plan.primary.availableAtEpochMs, plan.audio?.availableAtEpochMs)
        require(deadlines.all { it >= 0 }) { "Invalid source availability timestamp." }
        val deadline = deadlines.maxOrNull() ?: return
        val now = nowEpochMs()
        require(now >= 0) { "Invalid source availability clock." }
        if (deadline <= now) return
        val remaining = deadline - now
        require(remaining <= MAX_WAIT_MS) { "Source playback wait exceeds the supported bound." }
        // One cancellable, monotonic delay preserves the declared wait across wall-clock changes.
        delay(remaining)
    }
}
