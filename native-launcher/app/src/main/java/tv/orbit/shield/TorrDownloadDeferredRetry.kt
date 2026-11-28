package tv.orbit.shield

/** Retry timing for the download worker, using its monotonic clock. */
internal class TorrDownloadDeferredRetry {
    private data class Schedule(val offset: Long, val attempts: Int, val deadline: Long)

    private val schedules = mutableMapOf<String, Schedule>()

    fun defer(id: String, offset: Long, reason: String, nowMs: Long): Boolean {
        if (!isTransientTorrDownloadFailure(reason)) return false
        val previous = schedules[id]?.takeUnless { offset > it.offset }
        val attempts = previous?.attempts ?: 0
        val delay = when (attempts) {
            0 -> 15_000L
            1 -> 30_000L
            2 -> 60_000L
            else -> return false
        }
        val deadline = nowMs.coerceAtMost(Long.MAX_VALUE - delay) + delay
        schedules[id] = Schedule(previous?.offset ?: offset, attempts + 1, deadline)
        return true
    }

    fun deadline(id: String): Long? = schedules[id]?.deadline

    fun forget(id: String) {
        schedules.remove(id)
    }

    fun ids(): Set<String> = schedules.keys.toSet()
}
