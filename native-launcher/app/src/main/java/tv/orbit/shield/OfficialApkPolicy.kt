package tv.orbit.shield

import org.json.JSONObject
import java.net.URI
import java.util.Locale

/** Release metadata is untrusted. The player pin is independent of GitHub's latest release. */
internal object OfficialApkPolicy {
    const val VLC_PACKAGE = "tv.gostex.vlc"
    const val TERMUX_PACKAGE = "com.termux"
    const val MAX_BYTES = 160L * 1024 * 1024
    data class Pin(val tag: String, val name: String, val bytes: Long, val sha256: String,
                   val certificateSha256: String, val versionCode: Long)
    data class Source(val repo: String, val asset: Regex, val pin: Pin? = null)
    data class Artifact(val url: String, val bytes: Long, val sha256: String)
    enum class InstalledState { MISSING, CURRENT, UPDATE_AVAILABLE, UNTRUSTED }
    // Pi setup only. Keep F-Droid separate from the GitHub app catalog and
    // never use this APK to update an existing installation from any channel.
    val termuxPin = Pin(
        tag = "0.118.3", name = "com.termux_1002.apk", bytes = 113880067,
        sha256 = "e6265a57eb5ca363808488e3b01955958bed93bc0c8a0d281849b363b11027ec",
        certificateSha256 = "228fb2cfe90831c1499ec3ccaf61e96e8e1ce70766b9474672ce427334d41c42",
        versionCode = 1002
    )
    val termuxApk = Artifact("https://f-droid.org/repo/${termuxPin.name}", termuxPin.bytes, termuxPin.sha256)
    private val hosts = setOf("api.github.com", "github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com")
    private val tagPattern = Regex("[A-Za-z0-9._-]{1,80}")
    private val shaPattern = Regex("sha256:[a-fA-F0-9]{64}")
    val sources = mapOf(
        "com.brouken.player" to Source("moneytoo/Player", Regex("Just\\.Player\\.v[0-9]+(?:\\.[0-9]+)+\\.apk")),
        "me.magnum.melonds" to Source("rafaelvcaetano/melonDS-android", Regex("app-gitHub-prod-release\\.apk")),
        "com.flycast.emulator" to Source("flyinghead/flycast", Regex("flycast-[0-9][A-Za-z0-9._-]*\\.apk")),
        "org.azahar_emu.azahar" to Source("azahar-emu/azahar", Regex("azahar-android-vanilla-[A-Za-z0-9._-]+\\.apk")),
        VLC_PACKAGE to Source("sevakode/gostex-ui", Regex("VLC-GOSTEX-3\\.7\\.2-android\\.apk"), Pin(
            tag = "vlc-gostex-3.7.2-3", name = "VLC-GOSTEX-3.7.2-android.apk", bytes = 122063874,
            sha256 = "d7e1f309ba1c0230a5483eef8fb82696500d5b599d06907560f3353bc4c294f1",
            certificateSha256 = "9340af47ef933a86522ef340fd33045a874deafe6ddbd02049d3d42a2f6e74c8", versionCode = 13070220
        ))
    )

    fun allowedUrl(url: String): Boolean = runCatching {
        val uri = URI(url)
        uri.scheme == "https" && uri.host?.lowercase(Locale.ROOT) in hosts && uri.rawUserInfo == null &&
            (uri.port == -1 || uri.port == 443) && uri.rawFragment == null
    }.getOrDefault(false)

    fun supports(pkg: String): Boolean = pkg == TERMUX_PACKAGE || pkg in sources
    fun pinFor(pkg: String): Pin? = if (pkg == TERMUX_PACKAGE) termuxPin else sources[pkg]?.pin

    fun releaseUrl(pkg: String): String {
        val source = sources[pkg] ?: error("Unknown source")
        val release = source.pin?.let { "tags/${it.tag}" } ?: "latest"
        return "https://api.github.com/repos/${source.repo}/releases/$release"
    }

    fun artifact(pkg: String, json: String): Artifact {
        val source = sources[pkg] ?: error("Unknown source")
        val release = JSONObject(json)
        require(!release.optBoolean("draft") && (source.pin != null || !release.optBoolean("prerelease")))
        val tag = release.getString("tag_name")
        require(tagPattern.matches(tag) && (source.pin == null || source.pin.tag == tag))
        val assets = release.getJSONArray("assets")
        require(assets.length() <= 1000)
        val matches = (0 until assets.length()).map { assets.getJSONObject(it) }.filter { source.asset.matches(it.optString("name")) }
        require(matches.size == 1)
        val asset = matches.single()
        val name = asset.getString("name")
        val size = asset.getLong("size")
        val digest = asset.getString("digest")
        require(size in 1..MAX_BYTES && shaPattern.matches(digest))
        val sha256 = digest.removePrefix("sha256:").lowercase(Locale.ROOT)
        val url = asset.getString("browser_download_url")
        require(allowedUrl(url) && url == "https://github.com/${source.repo}/releases/download/$tag/$name")
        source.pin?.let { require(name == it.name && size == it.bytes && sha256 == it.sha256) }
        return Artifact(url, size, sha256)
    }

    fun trustedSigners(pin: Pin, signers: List<String>): Boolean =
        signers.size == 1 && signers.single().lowercase(Locale.ROOT) == pin.certificateSha256

    fun installedState(pkg: String, versionCode: Long?, signers: List<String> = emptyList()): InstalledState {
        if (!supports(pkg)) return InstalledState.UNTRUSTED
        if (versionCode == null) return InstalledState.MISSING
        if (versionCode < 0) return InstalledState.UNTRUSTED
        val pin = pinFor(pkg) ?: return InstalledState.CURRENT
        if (!trustedSigners(pin, signers)) return InstalledState.UNTRUSTED
        if (pkg == TERMUX_PACKAGE) return InstalledState.CURRENT
        return if (versionCode >= pin.versionCode) InstalledState.CURRENT else InstalledState.UPDATE_AVAILABLE
    }
}
