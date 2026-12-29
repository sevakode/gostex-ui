package tv.orbit.shield

import java.util.zip.ZipFile

/** Only notices in the installed base APK are eligible. No provider or storage access. */
internal class ReleaseDocument private constructor(
    val label: String,
    val paths: List<String>,
) {
    fun read(apk: String): String = ZipFile(apk).use { zip ->
        var remaining = 256L * 1024
        val contents = paths.associateWith { path ->
            val entry = requireNotNull(zip.getEntry(path))
            require(entry.size in 1..remaining)
            remaining -= entry.size
            zip.getInputStream(entry).bufferedReader().use { it.readText() }.also { require(it.isNotBlank()) }
        }
        // Keep every module credit when several AndroidX modules ship the same text.
        if (paths.first().startsWith("META-INF/androidx/")) {
            contents.keys.groupBy { contents.getValue(it) }.entries.joinToString("\n\n") { (text, names) ->
                names.joinToString("\n") { it.substringAfter("META-INF/").substringBeforeLast('/').replace('/', '.') } +
                    "\n\n" + text
            }
        } else contents.values.joinToString("\n\n")
    }

    companion object {
        const val DESCRIPTIONS = "assets/DESCRIPTION-LICENSE.txt"
        const val SERVER_SOURCE = "assets/third-party/torrserver/SOURCE.txt"
        const val SERVER_LICENSE = "assets/third-party/torrserver/LICENSE.txt"
        private const val PROJECT = "assets/licenses/gostex-MIT.txt"
        private val names = mapOf(
            "commons-codec" to "Apache Commons Codec",
            "commons-compress" to "Apache Commons Compress",
            "commons-io" to "Apache Commons IO",
            "commons-lang3" to "Apache Commons Lang",
            "junrar" to "Junrar",
            "slf4j-api" to "SLF4J API",
            "xz" to "XZ for Java",
        )

        fun index(apk: String): List<ReleaseDocument> = ZipFile(apk).use { zip ->
            val entries = zip.entries().asSequence().map { it.name }
                .filter { it.endsWith(".txt") }.sorted().toList()
            buildList {
                add(ReleaseDocument("GOSTEX · MIT", listOf(PROJECT)))
                add(ReleaseDocument(DESCRIPTIONS, listOf(DESCRIPTIONS)))
                for (path in listOf(SERVER_SOURCE, SERVER_LICENSE)) {
                    if (path in entries) add(ReleaseDocument(path, listOf(path)))
                }
                val androidX = entries.filter { it.startsWith("META-INF/androidx/") &&
                    (it.endsWith("/LICENSE.txt") || it.endsWith("/NOTICE.txt")) }
                if (androidX.isNotEmpty()) add(ReleaseDocument("AndroidX", androidX))
                val components = entries.filter { it.startsWith("assets/licenses/") && it != PROJECT }
                    .groupBy { it.substringAfterLast('/').removeSuffix(".txt")
                        .removeSuffix("-NOTICE").removeSuffix("-LICENSE").removeSuffix("-COPYING") }
                for ((id, paths) in components) {
                    val name = names[id.substringBeforeLast('-')]
                    val label = if (name == null) id else name + " · " + id.substringAfterLast('-')
                    add(ReleaseDocument(label, paths.sortedByDescending { it.endsWith("-NOTICE.txt") }))
                }
            }
        }
    }
}
