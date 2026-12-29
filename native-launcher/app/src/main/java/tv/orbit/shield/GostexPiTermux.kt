package tv.orbit.shield

import android.content.ComponentName

/** Absolute paths inside stock Termux, passed to its service. These are never opened by GOSTEX. */
internal object GostexPiTermux {
    val service = ComponentName("com.termux", "com.termux.app.RunCommandService")
    private const val FILES = "/data/data/com.termux/files"
    const val BIN = "$FILES/usr/bin"
    const val HOME = "$FILES/home"
    const val ROOT = "$HOME/.gostex-pi"
    const val SDK = "@earendil-works/pi-coding-agent"
    const val VERSION = "1.12.0"
    const val CLI = "$ROOT/node_modules/$SDK/dist/bundle/cli.js"
}

// Both setup methods show and transfer exactly this text. Only the owner runs it in Termux.
// Repeating the step leaves the same last property on a stock installation.
internal const val TERMUX_ACCESS_LINE = "(cd ~/.termux && (tail -n1 termux.properties | grep -qx allow-external-apps=true" +
    " || printf '\\nallow-external-apps=true\\n' >> termux.properties)) && termux-reload-settings"

/** Each handoff gets a new short filename in Termux's downloads directory. */
internal class PiAccessFile {
    val subject = "gx" + kotlin.random.Random.nextInt(100000, 1000000)
    // The Termux 0.118.3 text receiver appends this extension to EXTRA_SUBJECT.
    val name = "$subject.txt"
    val command = "sh $name"
}
