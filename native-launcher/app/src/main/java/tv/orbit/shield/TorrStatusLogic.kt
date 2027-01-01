package tv.orbit.shield

/** The server reports the torrent cache, never a percentage saved to disk. */
internal fun torrentBufferTarget(target: Long?, fileSize: Long?): Long? =
    target?.takeIf { it > 0 }?.let { minOf(it, fileSize?.takeIf { size -> size > 0 } ?: it) }

internal fun transferPercent(bytes: Long?, total: Long?): Int? {
    if (bytes == null || bytes < 0 || total == null || total <= 0) return null
    if (bytes >= total) return 100
    return (bytes.toDouble() * 100 / total).toInt().coerceAtMost(99)
}

/** Measure only time observed during this preparation, never time spent in another app. */
internal class BufferProgressWatch {
    private var lastBytes: Long? = null
    private var lastTime: Long? = null

    fun sample(bytes: Long?, now: Long): Boolean {
        if (lastBytes != bytes || lastTime == null) {
            lastTime = now
            lastBytes = bytes
        }
        return now - (lastTime ?: now) >= 12_000L
    }
}
