"""Run host regressions against the production policy extracted from the VLC patch.

These deterministic tests cover policy decisions and modeled event sequences,
not Android lifecycle or LibVLC callback integration.
"""
# Copyright (C) 2026 GOSTEX contributors. GPL-2.0-or-later.
from pathlib import Path
import re
import subprocess
import tempfile

from kotlin_toolchain import COMPILER, JAVA, ROOT


PATCH_DIR = ROOT / "native-launcher/vlc-patch/3.7.2"
POLICY_PATH = "application/vlc-android/src/org/videolan/vlc/gui/video/GostexTrackPolicy.kt"
PLAYER_PATH = "application/vlc-android/src/org/videolan/vlc/gui/video/VideoPlayerActivity.kt"
PLAYLIST_PATH = "application/vlc-android/src/org/videolan/vlc/media/PlaylistManager.kt"
TESTS = ("TrackPolicyTest.kt", "TrackRaceSequenceTest.kt", "ViewIntentPolicyTest.kt")


def patch_section(patch: str, path: str) -> str:
    header = f"diff --git a/{path} b/{path}\n"
    if patch.count(header) != 1:
        raise ValueError(f"Expected exactly one patch for {path}")
    return patch.split(header, 1)[1].split("\ndiff --git ", 1)[0]


def extract_policy(patch: str) -> str:
    section = patch_section(patch, POLICY_PATH)
    lines = section.splitlines()
    if "--- /dev/null" not in lines or f"+++ b/{POLICY_PATH}" not in lines:
        raise ValueError("Policy must be a wholly added source file")
    hunks = [index for index, line in enumerate(lines) if line.startswith("@@")]
    if len(hunks) != 1:
        raise ValueError("Expected one complete policy source hunk")
    hunk = hunks[0]
    match = re.fullmatch(r"@@ -0,0 \+1,(\d+) @@", lines[hunk])
    body = lines[hunk + 1:]
    if not match or len(body) != int(match[1]) or any(not line.startswith("+") for line in body):
        raise ValueError("Policy patch is incomplete or has unexpected context")
    return "\n".join(line[1:] for line in body) + "\n"


def natural_end_fixture(patch: str) -> str:
    playlist = patch_section(patch, PLAYLIST_PATH)
    # A direct VIEW already owns the surface on TV. Retain the PiP and playlist path.
    tv = playlist.split("if (!isBenchmark && AndroidDevices.isTv && isVideoPlaying)", 1)[1]
    assert "AppContextProvider.currentActivity as? VideoPlayerActivity" in tv
    assert re.search(r"if \(!gostexOwnsVideoSurface\(foreground\?\.action == Intent\.ACTION_VIEW, "
                     r"foreground\?\.data, mw\.uri, isInCustomPiP\)\) \{\n"
                     r"\+ +VideoPlayerActivity\.startOpened\(ctx, mw\.uri, currentIndex\)", tv)
    assert ("stopWithExit(false, false, naturalExit ?: Intent(EXIT_PLAYER))" in playlist
            and "sendBroadcast(exit)" in playlist)
    assert playlist.count("next(false, naturalExit)") == 1
    ended = playlist.split("MediaPlayer.Event.EndReached ->", 1)[1]
    capture, resumed = ended.split("determinePrevAndNextIndices(true, ::stillEndedMedia)", 1)
    assert all(value in capture for value in (
        "val endedMedia = getCurrentMedia()", "val endedUri = endedMedia.uri.toString()",
        "val endedIndex = currentIndex", "val endedPlayer = player.mediaplayer",
        "player.getCurrentTime()", "player.getLength()", "getCurrentMedia() === endedMedia",
    ))
    assert "(expandedIndex == -1 && !stillEndedMedia())" in resumed
    assert (resumed.index("setResumeProgram(") < resumed.index("if (!stillEndedMedia()) return")
            < resumed.index(".putExtra(GOSTEX_END_URI, endedUri)") < resumed.index("next(false, naturalExit)"))
    assert "endedSingleItem && mediaList.size() == 1 && !hasNext() && expandedIndex == -1" in resumed
    expanding = playlist.split("val ml = player.expand()", 1)[1]
    assert expanding.index("if (!stillCurrent())") < expanding.index("entryUrl = null")
    player = patch_section(patch, PLAYER_PATH)
    added = "\n".join(line[1:] for line in player.splitlines() if line.startswith("+") and not line.startswith("+++"))
    assert "MediaPlayer.Event.EndReached" not in added
    receiver = re.search(r"(?m)^    private fun onPlaylistExit\(intent: Intent\) \{\n[\s\S]*?^    \}", added)
    if not receiver:
        raise ValueError("Natural-end receiver must be included in the player patch")
    return '''package org.videolan.vlc.gui.video

private class Intent(val action: String = "") {
    private val extras = mutableMapOf<String, Any>()
    fun putExtra(key: String, value: Any) = apply { extras[key] = value }
    fun getStringExtra(key: String) = extras[key] as? String
    fun getLongExtra(key: String, fallback: Long) = extras[key] as? Long ?: fallback
    fun finished() = extras["tv.gostex.extra.PLAYBACK_FINISHED"] == true
}

private object PlaylistManager {
    const val GOSTEX_END_URI = "tv.gostex.internal.END_URI"
    const val GOSTEX_END_POSITION = "tv.gostex.internal.END_POSITION"
    const val GOSTEX_END_DURATION = "tv.gostex.internal.END_DURATION"
}

private class Player(private val videoUri: String?, private val gostexRequestedUri: String?,
                     private val pendingNewView: Boolean = false, private val gostexEpisodeStep: Int = 0,
                     private val scoped: Boolean = true) {
    companion object {
        const val RESULT_OK = -1
        const val ACTION_RESULT = "player.result"
        const val EXTRA_URI = "extra_uri"
        const val EXTRA_POSITION = "extra_position"
        const val EXTRA_DURATION = "extra_duration"
    }

    var result: Intent? = null
    var isFinishing = false
    var clearedProgress = false
    private fun gostexSeriesKey() = "series".takeIf { scoped }
    private fun gostexProgressKey() = gostexSeriesKey()
    private val gostexProgress = Progress()
    private inner class Progress {
        fun edit() = this
        fun remove(key: String) = this
        fun apply() { clearedProgress = true }
    }
    private fun finish() { isFinishing = true }
    private fun exitOK() { result = Intent(); finish() }
    private fun setResult(code: Int, intent: Intent) { check(code == RESULT_OK); result = intent }
    fun receive(intent: Intent) = onPlaylistExit(intent)

''' + receiver[0] + '''
}

fun main() {
    val first = "content://tv.orbit.shield.growing-video/first.mkv"
    val second = "content://tv.orbit.shield.growing-video/second.mkv"
    val eof = Intent().putExtra(PlaylistManager.GOSTEX_END_URI, first)
        .putExtra(PlaylistManager.GOSTEX_END_POSITION, 59_500L)
        .putExtra(PlaylistManager.GOSTEX_END_DURATION, 60_000L)
    val player = Player(first, first)
    player.receive(eof)
    val result = checkNotNull(player.result)
    check(player.isFinishing && player.clearedProgress && result.finished())
    check(result.getStringExtra("extra_uri") == first)
    check(result.getLongExtra("extra_position", -1) == 59_500L && result.getLongExtra("extra_duration", -1) == 60_000L)
    for (stale in listOf(Player(second, second), Player(first, second, pendingNewView = true))) {
        stale.receive(eof)
        check(stale.result == null && !stale.isFinishing && !stale.clearedProgress)
    }
    val generic = Player(first, first)
    generic.receive(Intent())
    check(generic.isFinishing && generic.result?.finished() == false && !generic.clearedProgress)
    for (other in listOf(Player(first, null), Player(first, first, scoped = false),
                        Player(first, second), Player(first, first, gostexEpisodeStep = 1))) {
        other.receive(eof)
        check(other.isFinishing && other.result?.finished() == false && !other.clearedProgress)
    }
    println("PASS: natural exit carries exact raw playback evidence; generic, unscoped, manual and stale exits stay distinct")
}
'''


def run(command: list[str]) -> None:
    result = subprocess.run(command, capture_output=True, text=True, timeout=90)
    if result.returncode:
        raise SystemExit(result.stdout + result.stderr)
    print(result.stdout, end="")


def check_source_build(patch: str) -> None:
    """Both Gradle projects are configured even for a build using prebuilt AARs."""
    player = patch_section(patch, "application/vlc-android/build.gradle")
    jni = patch_section((PATCH_DIR / "gostex-libvlcjni.patch").read_text(), "libvlc/build.gradle")
    for section, keys in (
            (player, ("build_host", "build_time", "build_revision")),
            (jni, ("build_libvlc_revision", "build_vlc_revision"))):
        added = [line[1:].strip() for line in section.splitlines() if line.startswith("+")]
        for key in keys:
            values = [line for line in added if line.startswith(f'resValue "string", "{key}",')]
            expected = {"build_host": "GOSTEX", "build_time": r"\d{4}-\d{2}-\d{2}"}.get(key, "[0-9a-f]{12}")
            if len(values) != 1 or not re.fullmatch(f'resValue "string", "{key}", "{expected}"', values[0]):
                raise ValueError(f"Missing public build metadata for {key}")


def main() -> None:
    patch = (PATCH_DIR / "gostex-vlc.patch").read_text()
    check_source_build(patch)
    policy = extract_policy(patch)
    compiler_classpath = ":".join(map(str, COMPILER))
    stdlib = str(COMPILER[1])
    with tempfile.TemporaryDirectory(prefix="gostex-vlc-policy-") as temporary:
        folder = Path(temporary)
        source = folder / "GostexTrackPolicy.kt"
        source.write_text(policy)
        for filename in TESTS:
            test = PATCH_DIR / filename
            classes = folder / test.stem
            run([str(JAVA), "-cp", compiler_classpath,
                 "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect",
                 "-classpath", stdlib, "-d", str(classes), str(source), str(test)])
            run([str(JAVA), "-cp", f"{classes}:{stdlib}",
                 f"org.videolan.vlc.gui.video.{test.stem}Kt"])
        eof = folder / "NaturalEndFixture.kt"
        eof.write_text(natural_end_fixture(patch))
        classes = folder / "natural-end"
        run([str(JAVA), "-cp", compiler_classpath,
             "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect",
             "-classpath", stdlib, "-d", str(classes), str(eof)])
        run([str(JAVA), "-cp", f"{classes}:{stdlib}", "org.videolan.vlc.gui.video.NaturalEndFixtureKt"])
    print("PASS: host tests use production policy and receiver from gostex-vlc.patch")


if __name__ == "__main__":
    main()
