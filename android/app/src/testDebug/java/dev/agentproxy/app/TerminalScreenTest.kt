package dev.agentproxy.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalScreenTest {
    private fun screen(cols: Int = 10, rows: Int = 4, vararg output: String) =
        TerminalScreen(cols, rows).apply { output.forEach { feed(it.toByteArray()) } }

    @Test
    fun printsLinesAndScrollsAtTheBottom() {
        val s = screen(10, 3, "one\r\ntwo\r\nthree\r\nfour")
        assertEquals(listOf("two", "three", "four"), s.text())
    }

    @Test
    fun wrapsOnlyWhenTheNextCharacterArrives() {
        val s = screen(5, 3, "abcde")
        assertEquals(listOf("abcde", "", ""), s.text())
        s.feed("f".toByteArray())
        assertEquals(listOf("abcde", "f", ""), s.text())
    }

    @Test
    fun cursorPositionAndErase() {
        val s = screen(10, 3, "xxxxxxxxxx\r\nyyyyyyyyyy\r\nzzzzzzzzzz", "\u001b[2;4H\u001b[K", "\u001b[1;1H\u001b[1J")
        assertEquals(listOf(" xxxxxxxxx", "yyy", "zzzzzzzzzz"), s.text())
        s.feed("\u001b[2J".toByteArray())
        assertEquals(listOf("", "", ""), s.text())
    }

    @Test
    fun redrawsInPlaceLikeAgentUis() {
        // Ink (Claude Code, Codex) erases its last frame with cursor-up and erase-line, then draws the next.
        val s = screen(20, 4, "> working.\r\nstatus: 1\r\n", "\u001b[2A\u001b[2K> working..\r\n\u001b[2Kstatus: 2\r\n")
        assertEquals(listOf("> working..", "status: 2", "", ""), s.text())
    }

    @Test
    fun alternateScreenRestoresTheMainOne() {
        val s = screen(10, 3, "shell\r\n", "\u001b[?1049h\u001b[Hfull app", "\u001b[?1049l")
        assertEquals("shell", s.text()[0])
        assertEquals(1, s.cursorY)
    }

    @Test
    fun scrollRegionKeepsTheFooter() {
        val s = screen(10, 4, "\u001b[4;1Hfooter", "\u001b[1;3r\u001b[1;1H", "a\r\nb\r\nc\r\nd")
        assertEquals(listOf("b", "c", "d", "footer"), s.text())
    }

    @Test
    fun insertAndDeleteCharacters() {
        val s = screen(10, 2, "abcdef", "\u001b[1;2H\u001b[2P")
        assertEquals("adef", s.text()[0])
        s.feed("\u001b[1;2H\u001b[1@X".toByteArray())
        assertEquals("aXdef", s.text()[0])
    }

    @Test
    fun coloursFromSgr() {
        val s = screen(10, 2, "\u001b[31mr\u001b[38;5;46mg\u001b[38;2;1;2;3mb\u001b[38:2::4:5:6mc\u001b[0md\u001b[7mi")
        val line = s.lines[0]
        assertEquals(TerminalScreen.palette(1), line.fg[0])
        assertEquals(TerminalScreen.palette(46), line.fg[1])
        assertEquals(0xFF010203.toInt(), line.fg[2])
        assertEquals(0xFF040506.toInt(), line.fg[3])
        assertEquals(TerminalScreen.DEFAULT, line.fg[4])
        assertTrue(line.bg[5] != TerminalScreen.DEFAULT)
    }

    @Test
    fun utf8SplitAcrossChunksAndWideCharacters() {
        val bytes = "é界!".toByteArray()
        val s = TerminalScreen(10, 2)
        s.feed(bytes, 0, 1)
        s.feed(bytes, 1, bytes.size - 1)
        assertEquals("é界!", s.text()[0])
        assertEquals(TerminalScreen.WIDE_TAIL, s.lines[0].chars[2])
        assertEquals(4, s.cursorX)
    }

    @Test
    fun skipsOscAndUnknownSequences() {
        val s = screen(20, 2, "\u001b]0;title\u0007\u001b[>4;2m\u001b[?25lok\u001bPq#0\u001b\\!", "\u001b(B")
        assertEquals("ok!", s.text()[0])
    }

    @Test
    fun resizeKeepsTheBottom() {
        val s = screen(10, 4, "a\r\nb\r\nc\r\nd")
        s.resize(5, 2)
        assertEquals(listOf("c", "d"), s.text())
        assertEquals(1, s.cursorY)
    }
}
