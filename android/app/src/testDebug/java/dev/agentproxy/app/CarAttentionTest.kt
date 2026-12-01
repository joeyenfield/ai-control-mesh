package dev.agentproxy.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarAttentionTest {
    private val body = """
        {"terminals": [
          {"session_id": "idle-1", "agent": "codex", "agent_name": "Codex", "machine_name": "laptop", "project": "/home/me/api/",
           "ended_at": null, "session_ended_at": null,
           "attention": {"kind": "idle", "since": "2026-12-01T10:00:00Z", "question": null}, "you": {"control": true}},
          {"session_id": "ask-1", "agent": "claude", "agent_name": "Claude Code", "machine_name": null, "project": "C:\\src\\site",
           "ended_at": null, "session_ended_at": null,
           "attention": {"kind": "question", "since": "2026-12-01T10:01:00Z", "question": "Do you want to make this edit?"},
           "you": {"control": false}},
          {"session_id": "busy", "agent": "qwen", "attention": null, "ended_at": null, "session_ended_at": null},
          {"session_id": "gone", "agent": "qwen", "ended_at": "2026-12-01T09:00:00Z",
           "attention": {"kind": "idle", "since": "x"}}
        ]}
    """.trimIndent()

    @Test
    fun keepsOnlyWaitingOpenAgentsQuestionsFirst() {
        val waiting = Waiting.parse(body)
        assertEquals(listOf("ask-1", "idle-1"), waiting.map { it.sessionId })
        val ask = waiting[0]
        assertEquals("Claude Code", ask.agent)
        assertEquals("", ask.machine)
        assertEquals("site", ask.project)
        assertEquals("Do you want to make this edit?", ask.question)
        assertFalse(ask.canReply)
        val idle = waiting[1]
        assertEquals("api", idle.project)
        assertEquals("laptop", idle.machine)
        assertTrue(idle.canReply)
    }

    @Test
    fun aNewWaitHasANewKey() {
        val first = Waiting.parse(body)[1]
        val later = first.copy(since = "2026-12-01T10:05:00Z")
        val asking = first.copy(kind = "question")
        assertTrue(first.key != later.key && first.key != asking.key)
    }

    @Test
    fun emptyOrOddBodies() {
        assertEquals(emptyList<Waiting>(), Waiting.parse("{}"))
        assertEquals(emptyList<Waiting>(), Waiting.parse("""{"terminals": [{"attention": {"kind": "idle"}}]}"""))
    }

    @Test
    fun numbersArePressedAndWordsAreSent() {
        for (spoken in listOf("2", "two", "Two.", "option two", "number 2")) {
            val input = Waiting.input(spoken)
            assertEquals(spoken, "2", input.optString("keys"))
            assertFalse(input.has("text"))
        }
        val message = Waiting.input("  run the tests again ")
        assertEquals("run the tests again", message.getString("text"))
        assertTrue(message.getBoolean("enter"))
        assertEquals("input", message.getString("type"))
        assertEquals("yes", Waiting.input("yes").getString("text"))
        assertEquals("12", Waiting.input("12").getString("text"))
    }
}
