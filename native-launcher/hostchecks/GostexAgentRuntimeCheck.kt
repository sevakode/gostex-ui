package tv.orbit.shield

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import android.content.Context
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URL
import java.net.URLStreamHandler
import java.security.cert.Certificate
import java.util.concurrent.LinkedBlockingQueue
import javax.net.ssl.HttpsURLConnection

// Run in an isolated JVM. Install the synthetic HTTPS handler before any runtime call.
private const val TOKEN = "synthetic-credential"
private val credentials = GostexAgentCredentials(TOKEN, "test-model")
private val replies = LinkedBlockingQueue<Reply>()

private class Reply(val code: Int, val content: String, val stall: Boolean = false) {
    val started = CompletableDeferred<Unit>()
    val closed = CompletableDeferred<Unit>()
    val payload = ByteArrayOutputStream()
    var path = ""
    var method = ""
    init { replies.add(this) }
}

private class Transport(url: URL, val reply: Reply) : HttpsURLConnection(url) {
    override fun connect() = Unit
    override fun usingProxy() = false
    override fun getCipherSuite() = "fixture"
    override fun getLocalCertificates(): Array<Certificate>? = null
    override fun getServerCertificates() = emptyArray<Certificate>()
    override fun disconnect() { reply.closed.complete(Unit) }
    override fun getOutputStream() = reply.payload
    override fun getInputStream() = reply.content.byteInputStream()
    override fun getContentLengthLong() = -1L
    override fun getResponseCode(): Int {
        check(!instanceFollowRedirects && !useCaches && connectTimeout > 0 && readTimeout > 0)
        check(getRequestProperty("Authorization") == "Bearer $TOKEN")
        check(url.host == "api.openai.com" && url.port == -1 && url.query == null && url.ref == null)
        reply.path = url.path
        reply.method = requestMethod
        reply.started.complete(Unit)
        if (reply.stall) runBlocking { withTimeout(5_000) { reply.closed.await() } }
        return reply.code
    }
}

private suspend fun expect(reason: GostexAgentError, action: suspend () -> Unit) {
    val failure = runCatching { action() }.exceptionOrNull()
    check(failure is GostexAgentException && failure.reason == reason)
    check(failure.cause == null && TOKEN !in failure.toString())
}

private fun output(items: String) = """{"status":"completed","output":[$items]}"""
private const val CALL = """{"type":"function_call","name":"status","call_id":"turn1","arguments":"{}"}"""
private const val ANSWER = """{"type":"message","role":"assistant","content":[{"type":"output_text","text":"Ready"}]}"""
private val tools = listOf(GostexAgentTool("status", "Queries status", JSONObject().put("type", "object")))
private val messages = listOf(GostexAgentMessage("user", "Status?"))

private suspend fun accessPolicy() {
    val context = Context("") { error("Access settings must not contact Termux") }
    val prefs = context.prefs
    val key = AgentAccessMode.KEY
    check(key == "agent.deviceAccess" && AgentAccessMode.decode(null) == AgentAccessMode.ASK)
    check(AgentAccessMode.read(context) == AgentAccessMode.ASK && prefs.values.isEmpty())
    for (invalid in listOf("", "ALLOW", "allow ", "unknown", true, 1)) {
        prefs.values[key] = invalid
        check(AgentAccessMode.read(context) == AgentAccessMode.CHAT)
        check(prefs.values[key] == invalid)
    }
    prefs.values["agent.model"] = "other"
    for (mode in AgentAccessMode.entries) {
        AgentAccessMode.save(context, mode)
        check(prefs.values[key] == mode.name.lowercase() && AgentAccessMode.read(context) == mode)
    }
    AgentAccessMode.save(context, AgentAccessMode.CHAT)
    prefs.writable = false
    expect(GostexAgentError.STORAGE) { AgentAccessMode.save(context, AgentAccessMode.ALLOW) }
    check(AgentAccessMode.read(context) == AgentAccessMode.CHAT && prefs.values["agent.model"] == "other")

    val registry = RuntimeActionRegistry
    val reads = mapOf("apps" to AgentRead.APPS, "games" to AgentRead.GAMES, "movies" to AgentRead.MOVIES)
    val status = mapOf("download_status" to AgentRead.DOWNLOADS, "playback_status" to AgentRead.PLAYER)
    val controls = setOf("open_screen", "open_app", "launch_game", "open_movie", "pause_download",
        "resume_download", "play_media", "pause_media", "next_media", "previous_media")
    check(registry.tools.map { it.name }.toSet() == controls + status.keys + "browse")
    suspend fun test(name: String, args: JSONObject, approval: AgentRead?) {
        check(registry.needsConfirmation(name) == (approval == null))
        expect(GostexAgentError.INPUT) { AgentAccessMode.CHAT.checkCall(name, args) }
        check(AgentAccessMode.ASK.checkCall(name, args) == approval)
        check(AgentAccessMode.ALLOW.checkCall(name, args) == null)
    }
    for ((collection, read) in reads) test("browse", JSONObject().put("collection", collection), read)
    for ((name, read) in status) test(name, JSONObject(), read)
    for (name in controls) test(name, JSONObject(), null)
    for (mode in AgentAccessMode.entries) {
        check(mode.availableTools(registry.tools) == if (mode == AgentAccessMode.CHAT) emptyList() else registry.tools)
        expect(GostexAgentError.INPUT) { mode.checkCall("unlisted", JSONObject()) }
        for (invalid in listOf(null, JSONObject.NULL, 0, "downloads", "APPS")) {
            expect(GostexAgentError.INPUT) { mode.checkCall("browse", JSONObject().put("collection", invalid)) }
        }
    }
    val none = AgentAccessMode.CHAT.availableTools(registry.tools)
    var executed = false
    suspend fun plain() = GostexAgentRuntime.respond(credentials, messages, none) { _, _ ->
        executed = true
        JSONObject()
    }
    val good = Reply(200, output(ANSWER))
    check(plain() == "Ready")
    val body = JSONObject(good.payload.toString("UTF-8"))
    check(!body.has("tools") && !body.has("parallel_tool_calls") && !body.has("tool_choice"))
    for (name in listOf("playback_status", "open_screen")) {
        Reply(200, output(CALL.replace("status", name)))
        expect(GostexAgentError.RESPONSE) { plain() }
    }
    check(!executed && replies.isEmpty())
    println("PASS: device access defaults, persisted choices, failed write rollback, all read/control gates and tool-free OpenAI chat")
}

private suspend fun navigation() {
    suspend fun action(name: String, result: JSONObject, terminal: Boolean) {
        val first = Reply(200, output(CALL.replace("status", name)))
        val followUp = Reply(200, output(ANSWER))
        var calls = 0
        val response = runCatching {
            GostexAgentRuntime.respond(credentials, messages, listOf(tools.single().copy(name = name))) { tool, _ ->
                check(tool == name)
                calls++
                result
            }
        }
        check(calls == 1 && first.closed.isCompleted)
        if (terminal) {
            check(response.exceptionOrNull() is GostexAgentNavigation)
            check(replies.poll() === followUp && !followUp.started.isCompleted)
        } else {
            check(response.getOrThrow() == "Ready" && followUp.closed.isCompleted)
            val input = JSONObject(followUp.payload.toString("UTF-8")).getJSONArray("input")
            check(input.getJSONObject(input.length() - 1).getString("output") == result.toString())
        }
        check(replies.isEmpty())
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
    println("PASS: OpenAI navigation stops before a second POST, errors and controls continue")
}

fun main() = runBlocking {
    URL.setURLStreamHandlerFactory { scheme ->
        if (scheme != "https") null else object : URLStreamHandler() {
            override fun openConnection(url: URL) = Transport(url, replies.remove())
        }
    }
    check(TOKEN !in credentials.toString())
    for (model in listOf("sk-private", "../responses", "bad?x", TOKEN, "")) {
        expect(GostexAgentError.INPUT) { GostexAgentRuntime.verify(GostexAgentCredentials(TOKEN, model)) }
    }
    expect(GostexAgentError.INPUT) { GostexAgentRuntime.verify(GostexAgentCredentials("key\nx", "model")) }
    val verify = Reply(200, """{"object":"model","id":"test-model"}""")
    GostexAgentRuntime.verify(credentials)
    check(verify.path == "/v1/models/test-model" && verify.method == "GET" && verify.payload.size() == 0)
    for ((code, reason) in mapOf(301 to GostexAgentError.RESPONSE, 401 to GostexAgentError.AUTH,
        403 to GostexAgentError.AUTH, 404 to GostexAgentError.MODEL, 429 to GostexAgentError.RATE_LIMIT,
        500 to GostexAgentError.NETWORK, 200 to GostexAgentError.RESPONSE)) {
        val error = Reply(code, TOKEN)
        expect(reason) { GostexAgentRuntime.verify(credentials) }
        check(error.closed.isCompleted)
    }
    Reply(200, "x".repeat(262145))
    expect(GostexAgentError.LIMIT) { GostexAgentRuntime.verify(credentials) }

    var executions = 0
    suspend fun chat() = GostexAgentRuntime.respond(credentials, messages, tools) { name, arguments ->
        check(name == "status" && arguments.length() == 0)
        executions++
        JSONObject().put("ok", true)
    }
    val first = Reply(200, output("""{"type":"reasoning","encrypted_content":"opaque"},$CALL"""))
    val second = Reply(200, output(ANSWER))
    check(chat() == "Ready" && executions == 1)
    for (reply in listOf(first, second)) {
        check(reply.path == "/v1/responses" && reply.method == "POST" && reply.closed.isCompleted)
        val payload = reply.payload.toString("UTF-8")
        check(TOKEN !in payload)
        val request = JSONObject(payload)
        check(!request.getBoolean("store") && !request.getBoolean("parallel_tool_calls"))
        check(request.getJSONArray("tools").getJSONObject(0).getBoolean("strict"))
    }
    val input = JSONObject(second.payload.toString("UTF-8")).getJSONArray("input")
    check(input.length() == 4 && input.getJSONObject(1).getString("encrypted_content") == "opaque")
    check(input.getJSONObject(2).getString("call_id") == "turn1")
    val result = input.getJSONObject(3)
    check(result.getString("type") == "function_call_output" && result.getString("call_id") == "turn1")
    check(JSONObject(result.getString("output")).getBoolean("ok"))
    for (bad in listOf(output(CALL.replace("status", "shell")), output(CALL.replace("{}", "[]")),
        output(CALL.replace("{}", "{} garbage")), output(CALL).replace("completed", "incomplete"),
        output("""{"type":"unknown"}"""), output(""))) {
        Reply(200, bad)
        expect(GostexAgentError.RESPONSE) { chat() }
    }
    Reply(200, output("$CALL,$CALL"))
    expect(GostexAgentError.LIMIT) { chat() }
    check(executions == 1)
    repeat(2) { Reply(200, output(CALL)) }
    expect(GostexAgentError.RESPONSE) { chat() }
    check(executions == 2)
    repeat(5) { Reply(200, output(CALL.replace("turn1", "turn$it"))) }
    expect(GostexAgentError.LIMIT) { chat() }
    check(executions == 6)
    val blocked = Reply(200, output(CALL), stall = true)
    withTimeout(2_000) {
        val job = launch { chat() }
        blocked.started.await()
        job.cancelAndJoin()
        blocked.closed.await()
    }
    check(executions == 6 && replies.isEmpty())
    accessPolicy()
    navigation()
    println("PASS: credentials, model GET, safe errors, response bounds, tool replay, rejected calls, cancellation")
}
