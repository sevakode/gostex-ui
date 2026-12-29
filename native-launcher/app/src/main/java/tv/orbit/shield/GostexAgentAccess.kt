package tv.orbit.shield

import android.content.Context
import org.json.JSONObject

internal enum class AgentRead { APPS, GAMES, MOVIES, DOWNLOADS, PLAYER }

internal enum class AgentAccessMode(val id: String) {
    CHAT("chat"), ASK("ask"), ALLOW("allow");

    fun availableTools(tools: List<GostexAgentTool>): List<GostexAgentTool> =
        if (this == CHAT) emptyList() else tools

    /** A returned read needs approval. Device controls always have their own confirmation. */
    fun checkCall(name: String, args: JSONObject): AgentRead? {
        fun reject(): Nothing = throw GostexAgentException(GostexAgentError.INPUT)
        if (this == CHAT) reject()
        val read = when (name) {
            "browse" -> when (args.opt("collection")) {
                "apps" -> AgentRead.APPS
                "games" -> AgentRead.GAMES
                "movies" -> AgentRead.MOVIES
                else -> reject()
            }
            "download_status" -> AgentRead.DOWNLOADS
            "playback_status" -> AgentRead.PLAYER
            "open_screen", "open_app", "launch_game", "open_movie",
            "pause_download", "resume_download",
            "play_media", "pause_media", "next_media", "previous_media" -> null
            else -> reject()
        }
        return if (this == ASK) read else null
    }

    companion object {
        const val KEY = "agent.deviceAccess"

        fun decode(value: String?): AgentAccessMode =
            if (value == null) ASK else entries.firstOrNull { it.id == value } ?: CHAT

        fun read(context: Context): AgentAccessMode = try {
            decode(context.getSharedPreferences("orbit", Context.MODE_PRIVATE).getString(KEY, null))
        } catch (_: RuntimeException) {
            CHAT
        }

        fun save(context: Context, mode: AgentAccessMode) = commitAgentChoice(context, KEY, mode.id)
    }
}
