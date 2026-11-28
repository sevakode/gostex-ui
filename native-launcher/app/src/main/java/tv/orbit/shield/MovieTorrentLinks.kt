package tv.orbit.shield

import java.util.Locale

internal data class MovieTorrentRef(val hash: String, val backend: TorrBackend) {
    init { require(hash.matches(infoHash)) }

    val uri: String
        get() {
            val scheme = when (backend) {
                TorrBackend.EXTERNAL -> "torrserver"
                TorrBackend.BUNDLED -> "torrserver-bundled"
            }
            return "$scheme://${hash.lowercase(Locale.ROOT)}"
        }

    companion object {
        private val infoHash = Regex("(?i)[0-9a-f]{40}")
        private val directSource = Regex("(?i)(torrserver|torrserver-bundled)://([0-9a-f]{40})")

        fun parse(value: String): MovieTorrentRef? {
            val (scheme, hash) = directSource.matchEntire(value)?.destructured ?: return null
            val backend = if (scheme.equals("torrserver", ignoreCase = true)) TorrBackend.EXTERNAL else TorrBackend.BUNDLED
            return MovieTorrentRef(hash.lowercase(Locale.ROOT), backend)
        }
    }
}

/** Count cards that depend on this server entry; magnet sources can recreate it separately. */
internal fun linkedTorrentMovieCount(movies: List<SavedMovie>, hash: String, backend: TorrBackend = TorrBackend.EXTERNAL): Int {
    val target = MovieTorrentRef(hash, backend).uri
    return movies.count { movie -> movie.sources.any { it.uri.equals(target, ignoreCase = true) } }
}

/** Known torrent identities already present in media, including self-contained magnets. */
internal fun linkedTorrentHashes(movies: List<SavedMovie>, backend: TorrBackend = TorrBackend.EXTERNAL): Set<String> = movies.asSequence()
    .flatMap { it.sources.asSequence() }
    .mapNotNull { source ->
        val direct = MovieTorrentRef.parse(source.uri)
        if (direct != null) direct.hash.takeIf { direct.backend == backend }
        else if (backend == TorrBackend.EXTERNAL) magnetHash(source.uri) else null
    }
    .toSet()

private fun magnetHash(uri: String): String? {
    if (!uri.startsWith("magnet:?", ignoreCase = true)) return null
    return uri.substringAfter('?').split('&').firstNotNullOfOrNull { parameter ->
        val pair = parameter.split('=', limit = 2)
        if (pair.size != 2 || !pair[0].equals("xt", ignoreCase = true)) null
        else runCatching { java.net.URLDecoder.decode(pair[1], "UTF-8") }.getOrNull()
            ?.takeIf { it.startsWith("urn:btih:", ignoreCase = true) }
            ?.substringAfterLast(':')?.let(::decodeTorrentHash)
    }
}

private fun decodeTorrentHash(value: String): String? {
    if (value.matches(Regex("(?i)[0-9a-f]{40}"))) return value.lowercase(Locale.ROOT)
    if (!value.matches(Regex("(?i)[a-z2-7]{32}"))) return null
    val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    var bits = 0
    var accumulator = 0
    val bytes = ArrayList<Byte>(20)
    for (character in value.uppercase(Locale.ROOT)) {
        accumulator = (accumulator shl 5) or alphabet.indexOf(character)
        bits += 5
        if (bits >= 8) {
            bits -= 8
            bytes.add(((accumulator shr bits) and 255).toByte())
            accumulator = accumulator and ((1 shl bits) - 1)
        }
    }
    return bytes.takeIf { it.size == 20 && bits == 0 }?.joinToString("") { "%02x".format(it.toInt() and 255) }
}
