package dev.gostex.desktop.platform

import dev.gostex.core.LaunchTarget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.awt.Desktop
import java.net.URI
import java.util.Locale

internal fun webAddress(value: String): URI? =
    parseAddress(value)?.takeIf {
        it.scheme.lowercase(Locale.ROOT) in setOf("https", "http") &&
            it.userInfo == null && it.port in -1..65535
    }

internal fun steamAppId(value: String): UInt? {
    fun appId(text: String) = text.takeIf { it.isNotEmpty() && it.all { ch -> ch in '0'..'9' } }
        ?.toUIntOrNull()?.takeIf { it != 0u }

    appId(value)?.let { return it }
    val uri = parseAddress(value) ?: return null
    if (uri.userInfo != null || uri.port != -1) return null
    val path = uri.rawPath.split('/')
    return when {
        uri.scheme.equals("steam", true) && uri.host.equals("run", true) &&
            uri.rawQuery == null && uri.rawFragment == null && path.size == 2 -> appId(path[1])
        uri.scheme.equals("https", true) && uri.host.equals("store.steampowered.com", true) &&
            path.size >= 3 && path[1] == "app" -> appId(path[2])
        else -> null
    }
}

private fun parseAddress(value: String): URI? =
    value.takeIf { it.length <= 4096 }
        ?.let { runCatching { URI(it) }.getOrNull() }
        ?.takeIf { it.isAbsolute && !it.host.isNullOrBlank() }

internal fun LaunchTarget.externalUri(): URI = when (this) {
    is LaunchTarget.Web -> requireNotNull(webAddress(url)) { "Invalid web address" }
    is LaunchTarget.Steam -> {
        require(appId != 0u) { "Invalid Steam App ID" }
        URI("steam://run/$appId")
    }
    is LaunchTarget.Process, is LaunchTarget.Rom -> error("A local target has no external URI")
}

internal object DesktopLinkLauncher {
    suspend fun open(target: LaunchTarget) = runInterruptible(Dispatchers.IO) {
        val uri = target.externalUri()
        when {
            System.getProperty("os.name").startsWith("Linux") ->
                dispatch("/usr/bin/xdg-open", uri)
            System.getProperty("os.name").startsWith("Mac") ->
                dispatch("/usr/bin/open", uri)
            else -> Desktop.getDesktop().browse(uri)
        }
    }

    private fun dispatch(opener: String, uri: URI) {
        val process = ProcessBuilder(opener, uri.toASCIIString())
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        process.outputStream.close()
        // A handler can stay alive as long as its browser. Catch early dispatch errors
        // without treating the handler as the game or waiting for the browser to close.
        check(dispatchAccepted(process)) {
            "The system could not open the link"
        }
    }
}
