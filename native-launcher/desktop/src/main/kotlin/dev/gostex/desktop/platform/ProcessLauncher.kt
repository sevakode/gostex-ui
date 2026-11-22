package dev.gostex.desktop.platform

import dev.gostex.core.LaunchTarget
import dev.gostex.core.RomEmulator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

private const val FLATPAK_EXECUTABLE = "/usr/bin/flatpak"
private val flatpakId = Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+\\.[A-Za-z_][A-Za-z0-9_-]*")

internal fun validFlatpakId(value: String): Boolean = value.length <= 255 && flatpakId.matches(value)

internal class RomLaunchException(val messageKey: String) : IllegalArgumentException(messageKey)

// Desktop dispatchers may stay alive while the external app runs, or exit after handing it off.
internal fun dispatchAccepted(process: Process): Boolean =
    !process.waitFor(2, TimeUnit.SECONDS) || process.exitValue() == 0

/** Runs exact argument vectors; a shell is never inserted between GOSTEX and the application. */
class ProcessLauncher {
    suspend fun launch(target: LaunchTarget.Rom): Process = withContext(Dispatchers.IO) {
        val rom = runCatching { Path.of(target.path) }.getOrNull()
        if (rom == null || !rom.isAbsolute || !Files.isRegularFile(rom) || !Files.isReadable(rom)) {
            throw RomLaunchException("rom_unavailable")
        }
        target.disc?.let { guard ->
            val worker = currentCoroutineContext()
            try {
                require(validDiscGuard(guard, target.path))
                val verifier = PortableDiscVerifier(Path.of(guard.root), guard.files.associateBy { it.path },
                    verifyPayload = false) { worker.ensureActive() }
                require(verifier.disc(guard.files.first()) == guard)
            } catch (_: IOException) {
                throw RomLaunchException("disc_changed")
            } catch (_: IllegalArgumentException) {
                throw RomLaunchException("disc_changed")
            } catch (_: IllegalStateException) {
                worker.ensureActive()
                throw RomLaunchException("disc_changed")
            }
        }
        val request = when (val emulator = target.emulator) {
            is RomEmulator.Native -> {
                val executable = runCatching { Path.of(emulator.executable) }.getOrNull()
                if (executable == null || !executable.isAbsolute ||
                    !Files.isRegularFile(executable) || !Files.isExecutable(executable)
                ) {
                    throw RomLaunchException("emulator_unavailable")
                }
                LaunchTarget.Process(emulator.executable, target.arguments + rom.toString())
            }
            is RomEmulator.Flatpak -> {
                require(validFlatpakId(emulator.appId)) { "Invalid Flatpak application ID" }
                if (!Files.isExecutable(Path.of(FLATPAK_EXECUTABLE))) {
                    throw RomLaunchException("flatpak_unavailable")
                }
                LaunchTarget.Process(
                    FLATPAK_EXECUTABLE,
                    listOf("run", emulator.appId) + target.arguments + rom.toString()
                )
            }
        }
        launch(request)
    }

    suspend fun launch(target: LaunchTarget.Process): Process {
        val request = target.copy(arguments = target.arguments.toList())
        return withContext(Dispatchers.IO) {
            val executable = Path.of(request.executable)
            require(executable.isAbsolute) { "Executable must be an absolute path" }
            require(Files.isRegularFile(executable) && Files.isExecutable(executable)) {
                "Executable must be an existing executable file"
            }
            require(request.arguments.none { '\u0000' in it }) { "Arguments cannot contain NUL" }
            val directory = request.workingDirectory?.let { value ->
                Path.of(value).also {
                    require(it.isAbsolute && Files.isDirectory(it)) {
                        "Working directory must be an existing absolute directory"
                    }
                }
            }
            ProcessBuilder(listOf(executable.toString()) + request.arguments)
                .directory(directory?.toFile())
                // External apps may write indefinitely; no undrained pipe can stall them.
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
                .also { it.outputStream.close() }
        }
    }

    /** Cancelling the caller interrupts this waiter, never the user's external application. */
    suspend fun awaitExit(process: Process): Int = runInterruptible(Dispatchers.IO) { process.waitFor() }

    internal suspend fun awaitDispatch(process: Process): Boolean =
        runInterruptible(Dispatchers.IO) { dispatchAccepted(process) }
}
