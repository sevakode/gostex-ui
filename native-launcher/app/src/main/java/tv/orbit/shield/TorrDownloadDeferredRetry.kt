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

    data class Choice(val job: TorrDownloadJob? = null, val wakeAt: Long? = null)

    /** The single worker cannot interrupt an episode once it starts prefetching it. */
    fun choose(eligible: List<TorrDownloadJob>, now: Long, hasReader: (String) -> Boolean): Choice {
        var watching = false
        for (job in eligible) {
            val retryAt = deadline(job.id) ?: continue
            if (!hasReader(job.id)) continue
            if (retryAt <= now) return Choice(job)
            watching = true
        }
        var wake: Long? = null
        for (job in eligible) {
            val retryAt = deadline(job.id)
            if (retryAt != null && retryAt > now) {
                wake = minOf(wake ?: retryAt, retryAt)
            } else if (watching && !job.pinned && job.prefetchMovieId.isNotBlank()) {
                // Closing the player does not wake the worker. Only recheck while
                // a ready prefetch is actually held, without shortening the retry.
                val recheck = now + 1_000L
                wake = minOf(wake ?: recheck, recheck)
            } else {
                return Choice(job)
            }
        }
        return Choice(wakeAt = wake)
    }

    fun forget(id: String) {
        schedules.remove(id)
    }

    fun ids(): Set<String> = schedules.keys.toSet()
}
