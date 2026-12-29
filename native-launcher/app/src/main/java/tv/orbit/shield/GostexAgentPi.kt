package tv.orbit.shield

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

// Pi owns its accounts. The only value that crosses restarts in GOSTEX is provider/model.
internal data class GostexPiModel(val provider: String, val model: String) {
    fun valid() = providerId.matches(provider) && modelId.matches(model) &&
        !provider.startsWith("sk-", true) && !model.startsWith("sk-", true)

    companion object {
        private val providerId = Regex("[a-zA-Z0-9][a-zA-Z0-9._-]{0,79}")
        // OpenRouter and other providers can use vendor/model:variant.
        private val modelId = Regex("[a-zA-Z0-9][a-zA-Z0-9._:+/@-]{0,199}")
        fun decode(value: String?): GostexPiModel? {
            if (value == null || value.length > 281 || '/' !in value) return null
            return GostexPiModel(value.substringBefore('/'), value.substringAfter('/')).takeIf { it.valid() }
        }
    }
}

// A broken or newer selection must never silently switch billing to a saved direct API key.
internal sealed interface GostexPiSelection {
    data object None : GostexPiSelection
    data object Invalid : GostexPiSelection
    data class Active(val item: GostexPiModel) : GostexPiSelection

    fun directIfAllowed(saved: GostexAgentCredentials?): GostexAgentCredentials? =
        if (this == None) saved else null
}

internal object GostexAgentPi {
    private const val KEY = "agent.piSelection"
    private fun prefs(context: Context) = context.getSharedPreferences("orbit", Context.MODE_PRIVATE)

    fun selected(context: Context): GostexPiSelection {
        val value = try {
            prefs(context).getString(KEY, null)
        } catch (_: ClassCastException) {
            return GostexPiSelection.Invalid
        } ?: return GostexPiSelection.None
        val item = GostexPiModel.decode(value) ?: return GostexPiSelection.Invalid
        return GostexPiSelection.Active(item)
    }

    fun select(context: Context, item: GostexPiModel?) {
        if (item != null && !item.valid()) throw GostexAgentException(GostexAgentError.INPUT)
        commitAgentChoice(context, KEY, item?.let { it.provider + "/" + it.model })
    }

    private fun invalid(): Nothing = throw GostexAgentException(GostexAgentError.RESPONSE)

    private fun request(op: String, item: GostexPiModel): JSONObject {
        if (!item.valid()) throw GostexAgentException(GostexAgentError.MODEL)
        return JSONObject().put("op", op).put("provider", item.provider).put("model", item.model)
    }

    suspend fun catalog(context: Context): List<GostexPiModel> {
        val response = GostexPiTransport.exchange(context, JSONObject().put("op", "catalog")) { _, _ -> invalid() }
        val rows = response.optJSONArray("models") ?: invalid()
        if (rows.length() > 2000) throw GostexAgentException(GostexAgentError.LIMIT)
        return (0 until rows.length()).mapNotNull { i ->
            val entry = rows.optJSONObject(i) ?: invalid()
            GostexPiModel(entry.opt("provider") as? String ?: invalid(), entry.opt("model") as? String ?: invalid())
                .takeIf { it.valid() }
        }.distinct()
    }

    suspend fun verify(context: Context, item: GostexPiModel) {
        GostexPiTransport.exchange(context, request("verify", item)) { _, _ -> invalid() }
    }

    suspend fun respond(
        context: Context, item: GostexPiModel, messages: List<GostexAgentMessage>, tools: List<GostexAgentTool>,
        execute: suspend (String, JSONObject) -> JSONObject,
    ): String {
        if (messages.size !in 1..32 || messages.last().role != "user" ||
            messages.sumOf { it.text.length.toLong() } > 24_000 ||
            messages.any { it.role !in setOf("user", "assistant") || it.text.isBlank() } ||
            tools.size > 32 || tools.distinctBy { it.name }.size != tools.size
        ) throw GostexAgentException(GostexAgentError.INPUT)
        val history = JSONArray()
        messages.forEach { history.put(JSONObject().put("role", it.role).put("text", it.text)) }
        val functions = JSONArray()
        tools.forEach { functions.put(JSONObject().put("name", it.name).put("description", it.description)
            .put("parameters", it.parameters)) }
        val result = GostexPiTransport.exchange(context,
            request("chat", item).put("messages", history).put("tools", functions), execute)
        return (result.opt("text") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: invalid()
    }
}

internal enum class PiRecovery { ACCOUNT, MODELS }

internal fun piRecovery(error: GostexAgentError, hasProvider: Boolean): PiRecovery? = when (error) {
    GostexAgentError.AUTH -> PiRecovery.ACCOUNT
    GostexAgentError.MODEL -> if (hasProvider) PiRecovery.MODELS else null
    else -> null
}
