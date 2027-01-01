"""Compile the launcher's local phrase parser and exercise it without Android or a provider."""
import os
from pathlib import Path
import re
import subprocess
import tempfile
import xml.etree.ElementTree as ET

from kotlin_toolchain import COMPILER, JAVA, ROOT

main = ROOT / "native-launcher/app/src/main"
src = main / "java/tv/orbit/shield"
commands = (src / "AgentLocalCommands.kt").read_text()
logic = commands[commands.index("internal sealed interface AgentLocalCommand"):commands.index("@Composable")]
store = (src / "TorrDownloadStore.kt").read_text()
model = store[store.index("internal const val TORR_WAITING_SERVER"):store.index("/** Download records")]
activity = (src / "MainActivity.kt").read_text()
open_tab = activity[activity.index("internal fun openAgentTab("):activity.index("internal fun consumeAgentTab")]
targets = set(re.findall(r'AgentLocalCommand.Open\("(\w+)"\)', logic))
assert targets == {"home", "apps", "movies", "library", "downloads"}
assert all(f'"{tab}" ->' in open_tab for tab in targets)
assert "LaunchedEffect(command)" in commands and "snapshotFlow { reply }" in commands
assert "localDownloadSummary(meter.state, meter.percent, meter.speed.takeIf { rate != null })" in commands
labels = set(re.findall(r"R.string.(agent_local_\w+)", commands))
for locale in ("", "-en", "-es", "-ru"):
    xml = ET.parse(main / f"res/values{locale}/agent_local.xml")
    assert {node.attrib["name"] for node in xml.findall("string") if (node.text or "").strip()} == labels

tests = r'''package tv.orbit.shield
import java.util.Locale
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.runBlocking

fun main() {
    Locale.setDefault(Locale.forLanguageTag("tr"))
    fun expect(expected: AgentLocalCommand?, vararg texts: String) {
        for (text in texts) check(parseAgentLocalCommand(text) == expected) { "Unexpected command: $text" }
    }
    expect(AgentLocalCommand.Open("home"), "Открой главную", "Домой!", "Open home", "Go home", "Abre inicio")
    expect(AgentLocalCommand.Open("library"), "Открой библиотеку.", "OPEN LIBRARY", "Abre la biblioteca")
    expect(AgentLocalCommand.Open("apps"), "ОТКРОЙ   приложения", "Open apps", "Abre las aplicaciones")
    expect(AgentLocalCommand.Open("movies"), "Открой медиа", "Open media", "Abre medios", "Abre películas")
    expect(AgentLocalCommand.Open("downloads"), "Открой загрузки", "Open downloads", "Abre descargas", "¡Abre descargas!")
    expect(AgentLocalCommand.Downloads, "  Что  качается? ", "Что скачивается", "Скорость загрузки",
        "What’s downloading?", "What is downloading?", "Download speed", "¿Qué se está descargando?",
        "que se esta descargando", "Velocidad de descarga")
    expect(AgentLocalCommand.Player, "Что играет?", "Что сейчас воспроизводится?", "What's playing?",
        "WHAT IS PLAYING?", "¿Qué se está reproduciendo?", "¿Qué suena?")
    expect(null, "", "?", " ".repeat(100) + "go home", "Что играет? И открой загрузки",
        "Открой медиа и удали всё", "Открой фильмы про космос", "открой\nзагрузки", "Open\tapps",
        "Open apps\u202e", "Open library; open downloads", "Open downloads\n", "Open settings",
        "Pause", "Играй", "Что играет в VLC?", "Oye, abre descargas", "open https://example.com")

    fun job(id: String, state: String) = TorrDownloadJob(id, "", 0, 1000, "File", "", "", "", 240, state = state)
    val paused = job("p", "paused")
    val running = job("r", "running")
    val queued = job("q", "queued")
    val finishing = job("f", "finalizing")
    val jobs = listOf(job("d", "done"), job("old", "error"))
    check(localDownload(jobs) == null)
    check(localDownload(jobs + paused) == paused)
    check(localDownload(jobs + paused + queued) == queued)
    check(localDownload(jobs + queued + finishing) == finishing)
    check(localDownload(jobs + queued + finishing + running) == running)
    check(downloadDisplayOffset(running, TorrDownloadProgress("other", 820)) == 240L)
    check(downloadDisplayOffset(running, TorrDownloadProgress("r", 820)) == 820L)
    check(downloadDisplayOffset(paused, TorrDownloadProgress("p", 820)) == 240L)
    check(localStatusLabel("  Episode 12  ") == "Episode 12")
    for (unsafe in listOf(" ", "file:///one", "https://example.org/video", "a\nb", "a\u202eb",
        "magnet:xt", "Bearer sample", "a".repeat(513))) check(localStatusLabel(unsafe) == null)
    runBlocking {
        val spoken = mutableListOf<String>()
        val summary = localDownloadSummary("Загружается", 52, "8 МБ/с")
        check(summary == "Загружается. 52%. 8 МБ/с")
        check(localDownloadSummary("Queued", null, null) == "Queued")
        check(localDownloadSummary("Pausa", 0, null) == "Pausa. 0%")
        val updates = flowOf(null, null, summary, "53%", "54%")
        speakFirstLocalStatus(updates) { spoken.add(it) }
        check(spoken == listOf(summary))
        speakFirstLocalStatus(updates) { spoken.add(it) }
        check(spoken == listOf(summary, summary))
    }
    println("PASS local agent: RU/EN/ES, five tabs, status queries, strict matching, live jobs and one speech reply per query")
}
'''
with tempfile.TemporaryDirectory(prefix="gostex-local-") as temp:
    folder = Path(temp)
    script = folder / "Local.kt"
    script.write_text(tests + model + logic)
    runtime = os.pathsep.join(map(str, [COMPILER[1], COMPILER[4]]))
    subprocess.run([JAVA, "-cp", os.pathsep.join(map(str, COMPILER)), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                    "-no-stdlib", "-no-reflect", "-classpath", runtime, "-d", folder / "out", script,
                    src / "TorrDownloadLiveProgress.kt", src / "HttpDownloadAdmission.kt"], check=True)
    subprocess.run([JAVA, "-cp", os.pathsep.join([str(folder / "out"), runtime]), "tv.orbit.shield.LocalKt"], check=True)
