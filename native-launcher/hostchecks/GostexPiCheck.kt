package tv.orbit.shield

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import java.io.File
import java.net.Socket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

private val model = GostexPiModel("example", "vendor/model:fast")
private val messages = listOf(GostexAgentMessage("user", "Привет\n'private';"))
private val tools = listOf(GostexAgentTool("browse", "Test", JSONObject().put("type", "object")))
private const val TOOL = """{"type":"tool","name":"browse","arguments":{"q":"й"}}"""

private suspend fun expect(reason: GostexAgentError, block: suspend () -> Unit) {
    try {
        block()
        error("Expected $reason")
    } catch (failure: GostexAgentException) {
        check(failure.reason == reason && failure.message == reason.name && failure.cause == null)
    }
}

private fun launchParameters(intent: Intent, script: String): Pair<Int, String> {
    check(intent.action == "com.termux.RUN_COMMAND")
    check(intent.component == ComponentName("com.termux", "com.termux.app.RunCommandService"))
    val extras = intent.extras
    check(extras.size == 5)
    check(extras["com.termux.RUN_COMMAND_PATH"] == "/data/data/com.termux/files/usr/bin/node")
    check((extras["com.termux.RUN_COMMAND_ARGUMENTS"] as Array<*>).toList() == listOf("--input-type=module", "-"))
    check(extras["com.termux.RUN_COMMAND_WORKDIR"] == "/data/data/com.termux/files/home/.gostex-pi")
    check(extras["com.termux.RUN_COMMAND_BACKGROUND"] == true)
    val stdin = extras["com.termux.RUN_COMMAND_STDIN"] as String
    check(stdin.substringAfter('\n') == script)
    val header = Regex("""const GOSTEX_PORT=(\d+);const GOSTEX_NONCE='([0-9a-f]{64})';""")
        .matchEntire(stdin.substringBefore('\n')) ?: error("Untrusted script prefix")
    return header.groupValues[1].toInt() to header.groupValues[2]
}

private class Peer(val socket: Socket) {
    private val reader = socket.getInputStream().bufferedReader()
    fun send(text: String) = socket.getOutputStream().write((text + "\n").toByteArray())
    fun receive() = JSONObject(checkNotNull(reader.readLine()))
    fun expectClose() = check(reader.readLine() == null)
}

private suspend fun exchange(
    script: String,
    badNonce: Boolean = false,
    reply: Peer.(JSONObject) -> Unit,
    client: suspend (Context) -> Unit,
) = coroutineScope {
    var started = false
    val context = Context(script) { intent ->
        check(!started)
        started = true
        val (port, token) = launchParameters(intent, script)
        launch(Dispatchers.IO) {
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 3000
                val peer = Peer(socket)
                val nonce = if (badNonce) "wrong" else token
                peer.send("""{"type":"hello","nonce":"$nonce"}""")
                if (!badNonce) peer.reply(peer.receive())
                peer.expectClose()
            }
        }
    }
    client(context)
    check(started)
}

private suspend fun selectionAndSetup(script: String) {
    val context = Context(script) { error("Unexpected service invocation") }
    val prefs = context.prefs
    prefs.values["agent.model"] = "unchanged"
    val direct = GostexAgentCredentials("synthetic", "unchanged")
    prefs.writable = false
    expect(GostexAgentError.STORAGE) { GostexAgentConnection.selectModel(context, "replacement") }
    check(GostexAgentConnection.selectedModel(context) == direct.model)
    expect(GostexAgentError.STORAGE) { GostexAgentPi.select(context, model) }
    check(GostexAgentPi.selected(context) == GostexPiSelection.None)
    prefs.writable = true
    check(GostexAgentPi.selected(context) == GostexPiSelection.None)
    check(GostexAgentPi.selected(context).directIfAllowed(direct) === direct)
    for (invalid in listOf(5, "", "no-separator", "example/sk-example", "bad provider/model", "p/" + "m".repeat(201))) {
        prefs.values["agent.piSelection"] = invalid
        repeat(2) {
            val restored = GostexAgentPi.selected(context)
            check(restored == GostexPiSelection.Invalid)
            check(restored.directIfAllowed(direct) == null && restored.directIfAllowed(null) == null)
            check(prefs.values["agent.piSelection"] == invalid)
        }
        prefs.writable = false
        expect(GostexAgentError.STORAGE) { GostexAgentPi.select(context, null) }
        check(GostexAgentPi.selected(context).directIfAllowed(direct) == null)
        prefs.writable = true
        GostexAgentPi.select(context, null)
        check(GostexAgentPi.selected(context).directIfAllowed(direct) === direct)
        check(GostexAgentPi.selected(context).directIfAllowed(null) == null)
        prefs.values["agent.piSelection"] = invalid
        GostexAgentPi.select(context, model)
        check(GostexAgentPi.selected(context) == GostexPiSelection.Active(model))
        check(GostexAgentPi.selected(context).directIfAllowed(direct) == null)
        check(prefs.values["agent.model"] == "unchanged")
    }
    expect(GostexAgentError.INPUT) { GostexAgentPi.select(context, model.copy(model = "x\ny")) }
    prefs.writable = false
    expect(GostexAgentError.STORAGE) { GostexAgentPi.select(context, null) }
    check(GostexAgentPi.selected(context) == GostexPiSelection.Active(model))
    prefs.writable = true
    GostexAgentPi.select(context, null)
    check(prefs.values == mapOf("agent.model" to "unchanged"))
    context.permission = -1
    expect(GostexAgentError.PI_SETUP) { GostexAgentPi.catalog(context) }
    context.permission = 0
    suspend fun unavailable(expected: GostexPiTransport.TermuxStatus) {
        check(GostexPiTransport.termuxStatus(context) == expected)
        expect(GostexAgentError.PI_SETUP) { GostexAgentPi.catalog(context) }
    }
    with(context.packageManager) {
        visible = false
        unavailable(GostexPiTransport.TermuxStatus.UNKNOWN)
        visible = true
        installed = false
        unavailable(GostexPiTransport.TermuxStatus.MISSING)
        installed = true
        enabled = false
        unavailable(GostexPiTransport.TermuxStatus.DISABLED)
        enabled = true
        hasService = false
        unavailable(GostexPiTransport.TermuxStatus.UNSUPPORTED)
        hasService = true
        exported = false
        unavailable(GostexPiTransport.TermuxStatus.UNSUPPORTED)
        exported = true
        permission = "com.termux.permission.TERMUX_INTERNAL"
        unavailable(GostexPiTransport.TermuxStatus.UNSUPPORTED)
        permission = "com.termux.permission.RUN_COMMAND"
        check(GostexPiTransport.termuxStatus(context) == GostexPiTransport.TermuxStatus.SUPPORTED)
    }
    println("PASS Termux missing, disabled, visibility error, no command service, restricted and supported")
    expect(GostexAgentError.INPUT) { GostexAgentPi.respond(context, model, messages, tools + tools) { _, _ -> error("unexpected") } }
}

private suspend fun normal(script: String) {
    exchange(script, reply = { request ->
        check(request.length() == 1 && request.getString("op") == "catalog")
        val row = """{"provider":"example","model":"vendor/model:fast"}"""
        send("""{"type":"result","models":[$row,$row,{"provider":"invalid provider","model":"b"}]}""")
    }) { check(GostexAgentPi.catalog(it) == listOf(model)) }

    exchange(script, reply = { request ->
        check(request.getString("op") == "verify" && request.getString("model") == model.model)
        check(request.getString("provider") == model.provider && request.length() == 3)
        send("""{"type":"result"}""")
    }) { GostexAgentPi.verify(it, model) }

    exchange(script, reply = { request ->
        check(request.getString("op") == "chat")
        check(request.getJSONArray("messages").getJSONObject(0).getString("text") == messages.single().text)
        check(request.getJSONArray("tools").getJSONObject(0).getString("name") == "browse")
        send(TOOL)
        val result = receive()
        check(result.getString("type") == "output" && result.getJSONObject("output").getString("q") == "й")
        send("""{"type":"result","text":"  Готово  "}""")
    }) { context ->
        val answer = GostexAgentPi.respond(context, model, messages, tools) { name, args ->
            check(name == "browse")
            args
        }
        check(answer == "Готово")
    }
}

private suspend fun navigation(script: String) {
    suspend fun action(name: String, result: JSONObject, terminal: Boolean) {
        exchange(script, reply = {
            send(TOOL.replace("browse", name))
            // The exchange fixture expects immediate EOF after a terminal tool.
            if (!terminal) {
                val frame = receive()
                check(frame.getString("type") == "output" && frame.getJSONObject("output").similar(result))
                send("""{"type":"result","text":"Ready"}""")
            }
        }) { context ->
            var calls = 0
            val response = runCatching {
                GostexAgentPi.respond(context, model, messages, listOf(tools.single().copy(name = name))) { tool, _ ->
                    check(tool == name)
                    calls++
                    result
                }
            }
            check(calls == 1)
            if (terminal) check(response.exceptionOrNull() is GostexAgentNavigation)
            else check(response.getOrThrow() == "Ready")
        }
    }
    val requested = JSONObject().put("status", "requested")
    for (name in listOf("open_screen", "open_app", "launch_game", "open_movie")) {
        action(name, requested, true)
        action(name, JSONObject().put("error", "unavailable"), false)
    }
    action("open_app", JSONObject().put("status", "requested").put("error", "stale_target"), false)
    action("open_app", JSONObject().put("status", "requested").put("other", true), false)
    action("open_app", JSONObject().put("status", "pending"), false)
    for (name in listOf("pause_media", "play_media", "next_media", "previous_media", "pause_download", "resume_download")) {
        action(name, requested, false)
    }
    println("PASS: Pi navigation closes the socket without output, errors and controls continue")
}

private suspend fun recovery(script: String) {
    for (hasProvider in listOf(false, true)) {
        check(piRecovery(GostexAgentError.AUTH, hasProvider) == PiRecovery.ACCOUNT)
        check(piRecovery(GostexAgentError.MODEL, hasProvider) == if (hasProvider) PiRecovery.MODELS else null)
        for (error in GostexAgentError.entries - setOf(GostexAgentError.AUTH, GostexAgentError.MODEL)) {
            check(piRecovery(error, hasProvider) == null)
        }
    }
    val direct = GostexAgentCredentials("synthetic", "unchanged")
    for (error in listOf(GostexAgentError.AUTH, GostexAgentError.MODEL)) {
        for (op in listOf("verify", "chat")) {
            exchange(script, reply = { request ->
                check(request.getString("op") == op && request.getString("provider") == model.provider)
                check(request.getString("model") == model.model)
                send("""{"type":"error","code":"${error.name}"}""")
            }) { context ->
                GostexAgentPi.select(context, model)
                val selected = GostexAgentPi.selected(context) as GostexPiSelection.Active
                expect(error) {
                    if (op == "verify") GostexAgentPi.verify(context, selected.item)
                    else GostexAgentPi.respond(context, selected.item, messages, tools) { _, _ -> error("Unexpected tool") }
                }
                val restored = GostexAgentPi.selected(context)
                check(restored == selected && restored.directIfAllowed(direct) == null)
            }
        }
    }
    println("PASS: Pi recovery preserves the selected model and blocks direct fallback")
}

private suspend fun failures(script: String) {
    suspend fun reject(
        reason: GostexAgentError = GostexAgentError.RESPONSE,
        badNonce: Boolean = false,
        sendFrame: Peer.() -> Unit,
    ) {
        exchange(script, badNonce, reply = { sendFrame() }) { context ->
            expect(reason) { GostexAgentPi.catalog(context) }
        }
    }
    reject(badNonce = true) { error("Request leaked before authentication") }
    reject { send(TOOL) }
    reject { send("""{"type":"result","models":[]}garbage""") }
    reject { socket.getOutputStream().write(byteArrayOf(-64, 10)) }
    reject(GostexAgentError.LIMIT) { send("a".repeat(262145)) }
    for (code in listOf("AUTH", "INPUT", "MODEL", "RESPONSE", "RATE_LIMIT", "LIMIT", "NETWORK", "STORAGE", "other")) {
        val reason = if (code == "other") GostexAgentError.RESPONSE else GostexAgentError.valueOf(code)
        reject(reason) { send("""{"type":"error","code":"$code","detail":"synthetic private message"}""") }
    }
    for (allowed in listOf(false, true)) {
        var calls = 0
        exchange(script, reply = {
            if (!allowed) send(TOOL.replace("browse", "unlisted"))
            else {
                repeat(4) {
                    send(TOOL)
                    check(receive().getString("type") == "output")
                }
                send(TOOL)
            }
        }) { context ->
            expect(if (allowed) GostexAgentError.LIMIT else GostexAgentError.RESPONSE) {
                GostexAgentPi.respond(context, model, messages, tools) { _, args -> calls++; args }
            }
            check(calls == if (allowed) 4 else 0)
        }
    }
}

private suspend fun cancellation(script: String) = coroutineScope {
    for (stage in listOf("accept", "hello", "response")) {
        val started = CompletableDeferred<Pair<Int, String>>()
        val context = Context(script) { started.complete(launchParameters(it, script)) }
        val job = launch { GostexAgentPi.catalog(context) }
        val (port, nonce) = started.await()
        val socket = if (stage == "accept") null else Socket("127.0.0.1", port)
        socket.use {
            val peer = socket?.let { it.soTimeout = 2000; Peer(it) }
            if (stage == "response") {
                checkNotNull(peer).send("""{"type":"hello","nonce":"$nonce"}""")
                peer.receive()
            }
            delay(50)
            withTimeout(1500) { job.cancelAndJoin() }
            peer?.expectClose()
        }
        check(runCatching { Socket("127.0.0.1", port).close() }.isFailure)
    }
}

fun main(args: Array<String>) = runBlocking {
    val script = File(args.single()).readText()
    selectionAndSetup(script)
    normal(script)
    navigation(script)
    recovery(script)
    failures(script)
    cancellation(script)
    println("PASS Pi selection, catalog, verify, chat, fixed stdin, loopback auth, frames, errors, tools, cancellation")
}
