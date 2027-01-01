package tv.orbit.shield

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.transformLatest

internal sealed interface MediaDownloadBadge {
    data class Running(val percent: Int?) : MediaDownloadBadge
    data class Paused(val percent: Int?) : MediaDownloadBadge
    data class Completed(val count: Int) : MediaDownloadBadge
}

internal object MediaDownloadBadges {
    private val jobs = TorrDownloadStore.jobs
    private val startup = TorrDownloadStartup.state
    private class Movie(val running: TorrDownloadJob? = null, val completed: Int = 0,
        val paused: TorrDownloadJob? = null)
    private class Projection(val rows: List<TorrDownloadJob>, val state: TorrDownloadStartupState) {
        val byMovie = if (state == TorrDownloadStartupState.READY) project(rows) else emptyMap()
        fun current() = rows === jobs.value && state == startup.value
    }

    // All visible cards share the same projection. Drop it when the last card stops collecting.
    private val badges = jobs.combine(startup, ::Projection).conflate().shareIn(
        CoroutineScope(SupervisorJob() + Dispatchers.Default),
        SharingStarted.WhileSubscribed(replayExpirationMillis = 0),
        replay = 1,
    )

    // A checkpoint can change without a new integer percent. Only the active tile samples speed.
    fun activeJob(movieId: String): Flow<TorrDownloadJob?> = badges.filter { it.current() }
        .map { it.byMovie[movieId]?.running }.distinctUntilChanged()

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observe(movieId: String): Flow<MediaDownloadBadge?> =
        badges
            // Unsubscription and replay reset can interleave with a new card collecting.
            .filter { it.current() }
            .transformLatest<Projection, MediaDownloadBadge?> { projection ->
                val movie = projection.byMovie[movieId]
                val job = movie?.running
                if (job == null) {
                    val paused = movie?.paused
                    emit(when {
                        movie == null -> null
                        movie.completed > 0 -> MediaDownloadBadge.Completed(movie.completed)
                        paused != null -> MediaDownloadBadge.Paused(transferPercent(paused.offset, paused.total))
                        else -> null
                    })
                    return@transformLatest
                }
                // Only a visible running card needs transient writes. A newer journal
                // invalidates the old job even while its replacement is still being indexed.
                TorrDownloadLiveProgress.current.collect { progress ->
                    if (projection.current()) {
                        val offset = downloadDisplayOffset(job, progress)
                        emit(MediaDownloadBadge.Running(transferPercent(offset, job.total)))
                    }
                }
            }
            .buffer(0)
            .distinctUntilChanged()

    private fun project(jobs: List<TorrDownloadJob>): Map<String, Movie> = buildMap {
        for (job in jobs) {
            val movieId = job.prefetchMovieId
            if (movieId.isEmpty()) continue
            val current = get(movieId)
            // The first active job wins, even when later siblings have completed.
            if (current?.running != null) continue
            when (job.state) {
                "running" -> put(movieId, Movie(running = job))
                "done" -> put(movieId, Movie(completed = (current?.completed ?: 0) + 1))
                "paused" -> if (current == null) put(movieId, Movie(paused = job))
            }
        }
    }
}
