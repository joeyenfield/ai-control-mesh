package dev.agentproxy.app

import org.json.JSONArray
import org.json.JSONObject

/**
 * An agent waiting for its user, from `GET /api/terminals?open=1`: the server's guess from the
 * terminal (`attention`), the same one the console's banner and phone notifications use.
 */
internal data class Waiting(
    val sessionId: String,
    val agent: String,
    val machine: String,
    val project: String,
    /** "question": it asks something; "idle": it finished and sits at its prompt. */
    val kind: String,
    val question: String,
    val since: String,
    /** Whether this user may type into it (sharing); only then is Reply offered. */
    val canReply: Boolean,
) {
    /** One wait: a new question, or a quiet agent that has since put a question up, is a new one. */
    val key: String get() = "$sessionId@$since@$kind"

    companion object {
        fun parse(body: String): List<Waiting> {
            val terminals: JSONArray = JSONObject(body).optJSONArray("terminals") ?: return emptyList()
            return (0 until terminals.length()).mapNotNull { index ->
                val item = terminals.optJSONObject(index) ?: return@mapNotNull null
                val attention = item.optJSONObject("attention") ?: return@mapNotNull null
                if (!item.isNull("ended_at") || !item.isNull("session_ended_at")) return@mapNotNull null
                val id = text(item, "session_id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                Waiting(
                    sessionId = id.take(200),
                    agent = text(item, "agent_name").ifBlank { text(item, "agent") }.ifBlank { "Agent" }.take(80),
                    machine = text(item, "machine_name").take(80),
                    project = text(item, "project").trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\').take(80),
                    kind = if (text(attention, "kind") == "question") "question" else "idle",
                    question = text(attention, "question").take(300),
                    since = text(attention, "since"),
                    canReply = item.optJSONObject("you")?.optBoolean("control") == true,
                )
            }.sortedByDescending { it.kind == "question" }
        }

        /**
         * What to type for a dictated reply. A lone number ("2", "two", "option two") is a key press,
         * which is how agents' choice prompts answer (Claude Code's 1/2/3); anything else is a
         * message followed by Enter, as the console's text box sends it.
         */
        fun input(reply: String): JSONObject {
            val words = reply.trim().lowercase().trimEnd('.', '!', '?').removePrefix("option ").removePrefix("number ")
            val digit = words.toIntOrNull()?.takeIf { it in 1..9 } ?: NUMBERS.indexOf(words).takeIf { it >= 1 }
            return JSONObject().put("type", "input").apply {
                if (digit != null) put("keys", digit.toString()) else put("text", reply.trim()).put("enter", true)
            }
        }

        private val NUMBERS = listOf("zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine")

        private fun text(item: JSONObject, key: String): String =
            if (item.isNull(key)) "" else item.optString(key).filterNot { it.isISOControl() }
    }
}
