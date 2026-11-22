package dev.gostex.core

/** Content identity is opaque; adapters retain the source's stable identifier. */
enum class ContentKind { GAME, APP, MEDIA }

/** Data describing an action. Only a platform adapter may execute it. */
sealed interface LaunchTarget {
    data class Web(val url: String) : LaunchTarget
    data class Steam(val appId: UInt) : LaunchTarget
    data class Rom(
        val path: String,
        val emulator: RomEmulator,
        val arguments: List<String> = emptyList(),
        val disc: RomDiscGuard? = null
    ) : LaunchTarget

    /** Arguments are separate values, never a shell command to concatenate or interpret. */
    data class Process(
        val executable: String,
        val arguments: List<String> = emptyList(),
        val workingDirectory: String? = null
    ) : LaunchTarget
}

/** A disc descriptor and its verified companions in the selected local copy. */
data class RomDiscGuard(val root: String, val files: List<RomDiscFile>)

data class RomDiscFile(val path: List<String>, val bytes: Long, val hash: String)

sealed interface RomEmulator {
    data class Native(val executable: String) : RomEmulator
    data class Flatpak(val appId: String) : RomEmulator
}

data class ContentItem(
    val id: String,
    val title: String,
    val description: String,
    val kind: ContentKind,
    val target: LaunchTarget
)

/** Existing Android card identities must survive future adapters without translation. */
fun gameContentKey(id: String): String = "game:$id"

fun appContentKey(packageName: String): String = "app:$packageName"
