package dev.gostex.desktop.platform

import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.Locale

/** The text KeyValues subset used by Steam installation metadata. */
internal class SteamKeyValues private constructor(private val entries: Map<String, Any>) {
    val keys get() = entries.keys
    fun text(key: String): String? = entries[key] as? String
    fun section(key: String): SteamKeyValues? = entries[key] as? SteamKeyValues

    companion object {
        fun read(file: Path, limit: Int): SteamKeyValues {
            require(Files.isRegularFile(file, NOFOLLOW_LINKS))
            val bytes = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(limit + 1) }
            require(bytes.size in 1..limit)
            val value = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
            return Parser(value.removePrefix("\uFEFF")).read()
        }
    }

    private class Parser(private val data: String) {
        private var position = 0

        fun read(): SteamKeyValues {
            val key = word().lowercase(Locale.ROOT)
            val value = section(1)
            skipSpace()
            require(position == data.length)
            return SteamKeyValues(mapOf(key to value))
        }

        private fun section(depth: Int): SteamKeyValues {
            require(depth <= 16 && peek() == '{')
            position++
            val fields = mutableMapOf<String, Any>()
            while (peek() != '}') {
                val key = word().lowercase(Locale.ROOT)
                require(key.isNotEmpty() && key.first() != '#' && key !in fields)
                fields[key] = if (peek() == '{') section(depth + 1) else word()
            }
            position++
            return SteamKeyValues(fields)
        }

        private fun word(): String {
            val current = peek()
            require(current != null && current != '{' && current != '}')
            if (current != '"') {
                val start = position
                while (position < data.length && !data[position].isWhitespace() && data[position] !in "{}\"") position++
                return data.substring(start, position)
            }

            position++
            val quoted = StringBuilder()
            while (position < data.length) {
                val ch = data[position++]
                when {
                    ch == '"' -> return quoted.toString()
                    ch == '\\' && data.getOrNull(position) in listOf('"', '\\') -> quoted.append(data[position++])
                    else -> quoted.append(ch)
                }
            }
            throw IllegalArgumentException("Unterminated Steam KeyValues string")
        }

        private fun peek(): Char? {
            skipSpace()
            return data.getOrNull(position)
        }

        private fun skipSpace() {
            while (position < data.length) {
                when {
                    data[position].isWhitespace() -> position++
                    data.startsWith("//", position) -> {
                        position += 2
                        while (position < data.length && data[position] != '\n' && data[position] != '\r') position++
                    }
                    else -> return
                }
            }
        }
    }
}
