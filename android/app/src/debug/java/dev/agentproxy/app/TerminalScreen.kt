package dev.agentproxy.app

/**
 * A small VT100/xterm screen: enough of the escape sequences coding agents' terminal UIs use
 * (cursor movement, erasing, scroll regions, the alternate screen, insert/delete, SGR colours) to
 * know what the agent's screen shows now. Output is fed as raw bytes, UTF-8 included; anything it
 * doesn't know is skipped. It only reads: replies the terminal would send (cursor reports) are dropped.
 *
 * Not thread-safe: the car's terminal watcher locks on it.
 */
internal class TerminalScreen(cols: Int, rows: Int) {
    var cols = cols.coerceIn(2, MAX_SIZE); private set
    var rows = rows.coerceIn(2, MAX_SIZE); private set

    /** One cell: a code point (0 is blank, WIDE_TAIL the right half of a wide character) and its colours. */
    class Line(cols: Int) {
        var chars = IntArray(cols)
        var fg = IntArray(cols)
        var bg = IntArray(cols)
        var bold = BooleanArray(cols)

        fun resize(cols: Int) {
            chars = chars.copyOf(cols); fg = fg.copyOf(cols); bg = bg.copyOf(cols); bold = bold.copyOf(cols)
        }

        fun clear(from: Int, to: Int, background: Int) {
            for (i in from.coerceAtLeast(0) until to.coerceAtMost(chars.size)) {
                chars[i] = 0; fg[i] = DEFAULT; bg[i] = background; bold[i] = false
            }
        }

        fun copyCell(from: Int, to: Int) {
            chars[to] = chars[from]; fg[to] = fg[from]; bg[to] = bg[from]; bold[to] = bold[from]
        }
    }

    private var main = MutableList(this.rows) { Line(this.cols) }
    private var saved: MutableList<Line>? = null
    val lines: List<Line> get() = main
    var cursorX = 0; private set
    var cursorY = 0; private set
    private var wrapPending = false
    private var autowrap = true
    private var top = 0
    private var bottom = this.rows - 1
    private var fg = DEFAULT
    private var bg = DEFAULT
    private var bold = false
    private var inverse = false
    private var savedCursor = intArrayOf(0, 0)

    // Parser state.
    private var state = GROUND
    private val params = StringBuilder()
    private var prefix = ' '
    private var intermediate = ' '
    private var utf8Need = 0
    private var utf8Value = 0

    fun resize(newCols: Int, newRows: Int) {
        val c = newCols.coerceIn(2, MAX_SIZE)
        val r = newRows.coerceIn(2, MAX_SIZE)
        if (c == cols && r == rows) return
        for (buffer in listOfNotNull(main, saved)) {
            buffer.forEach { it.resize(c) }
            // Rows taken away come off the top, as a terminal keeps the bottom where the cursor is.
            while (buffer.size > r) buffer.removeAt(0)
            while (buffer.size < r) buffer.add(Line(c))
        }
        if (rows > r) cursorY -= rows - r
        cols = c; rows = r
        top = 0; bottom = r - 1
        cursorX = cursorX.coerceIn(0, c - 1); cursorY = cursorY.coerceIn(0, r - 1)
        wrapPending = false
    }

    fun feed(data: ByteArray, offset: Int = 0, length: Int = data.size) {
        for (i in offset until offset + length) {
            val b = data[i].toInt() and 0xFF
            if (utf8Need > 0) {
                if (b and 0xC0 == 0x80) {
                    utf8Value = (utf8Value shl 6) or (b and 0x3F)
                    if (--utf8Need == 0) codePoint(utf8Value)
                    continue
                }
                utf8Need = 0
                codePoint(0xFFFD)
            }
            when {
                b < 0x80 -> codePoint(b)
                b and 0xE0 == 0xC0 -> { utf8Need = 1; utf8Value = b and 0x1F }
                b and 0xF0 == 0xE0 -> { utf8Need = 2; utf8Value = b and 0x0F }
                b and 0xF8 == 0xF0 -> { utf8Need = 3; utf8Value = b and 0x07 }
                else -> codePoint(0xFFFD)
            }
        }
    }

    private fun codePoint(c: Int) {
        when (state) {
            GROUND -> ground(c)
            ESCAPE -> escape(c)
            CHARSET -> state = GROUND
            CSI -> csi(c)
            OSC -> when (c) {
                0x07 -> state = GROUND
                0x1B -> state = STRING_END
            }
            STRING -> if (c == 0x1B) state = STRING_END
            STRING_END -> state = if (c == '\\'.code) GROUND else if (c == 0x1B) STRING_END else STRING
        }
    }

    private fun ground(c: Int) {
        when (c) {
            0x1B -> state = ESCAPE
            0x08 -> { if (cursorX > 0) cursorX--; wrapPending = false }
            0x09 -> { cursorX = ((cursorX / 8) + 1) * 8; if (cursorX >= cols) cursorX = cols - 1; wrapPending = false }
            0x0A, 0x0B, 0x0C -> lineFeed()
            0x0D -> { cursorX = 0; wrapPending = false }
            in 0x00..0x1F, 0x7F -> {}
            in 0x80..0x9F -> {}
            else -> put(c)
        }
    }

    private fun escape(c: Int) {
        state = GROUND
        when (c.toChar()) {
            '[' -> { state = CSI; params.setLength(0); prefix = ' '; intermediate = ' ' }
            ']' -> state = OSC
            'P', 'X', '^', '_' -> state = STRING
            '(', ')', '*', '+', '-', '.', '/', '#', '%' -> state = CHARSET
            '7' -> saveCursor()
            '8' -> restoreCursor()
            'D' -> lineFeed()
            'E' -> { cursorX = 0; lineFeed() }
            'M' -> reverseIndex()
            'c' -> reset()
            else -> {}
        }
    }

    private fun csi(c: Int) {
        val ch = c.toChar()
        when {
            ch in '0'..'9' || ch == ';' || ch == ':' -> { if (params.length < 256) params.append(ch) }
            ch in "?><=" && params.isEmpty() -> prefix = ch
            c in 0x20..0x2F -> intermediate = ch
            c in 0x40..0x7E -> { state = GROUND; dispatch(ch) }
            c == 0x1B -> state = ESCAPE
            c < 0x20 -> ground(c)
            else -> state = GROUND
        }
    }

    private fun number(list: List<Int>, index: Int, fallback: Int): Int =
        list.getOrNull(index)?.takeIf { it > 0 } ?: fallback

    private fun dispatch(final: Char) {
        val raw = params.toString()
        val list = raw.split(';').map { part -> part.substringBefore(':').toIntOrNull() ?: 0 }
        val n = number(list, 0, 1)
        if (intermediate != ' ') return
        if (prefix == '?') {
            if (final == 'h' || final == 'l') list.forEach { mode(it, final == 'h') }
            return
        }
        if (prefix != ' ') return
        when (final) {
            'A' -> moveTo(cursorX, (cursorY - n).coerceAtLeast(if (cursorY >= top) top else 0))
            'B', 'e' -> moveTo(cursorX, (cursorY + n).coerceAtMost(if (cursorY <= bottom) bottom else rows - 1))
            'C', 'a' -> moveTo(cursorX + n, cursorY)
            'D' -> moveTo(cursorX - n, cursorY)
            'E' -> moveTo(0, (cursorY + n).coerceAtMost(bottom))
            'F' -> moveTo(0, (cursorY - n).coerceAtLeast(top))
            'G', '`' -> moveTo(n - 1, cursorY)
            'H', 'f' -> moveTo(number(list, 1, 1) - 1, n - 1)
            'd' -> moveTo(cursorX, n - 1)
            'J' -> eraseDisplay(list.firstOrNull() ?: 0)
            'K' -> eraseLine(list.firstOrNull() ?: 0)
            'L' -> if (cursorY in top..bottom) repeat(n.coerceAtMost(rows)) { scrollDown(cursorY, bottom) }
            'M' -> if (cursorY in top..bottom) repeat(n.coerceAtMost(rows)) { scrollUp(cursorY, bottom) }
            '@' -> insertChars(n)
            'P' -> deleteChars(n)
            'X' -> main[cursorY].clear(cursorX, cursorX + n, bg)
            'S' -> repeat(n.coerceAtMost(rows)) { scrollUp(top, bottom) }
            'T' -> repeat(n.coerceAtMost(rows)) { scrollDown(top, bottom) }
            'r' -> {
                val t = number(list, 0, 1) - 1
                val b = number(list, 1, rows) - 1
                if (t < b && b < rows) { top = t; bottom = b; moveTo(0, 0) }
            }
            's' -> saveCursor()
            'u' -> restoreCursor()
            'm' -> sgr(raw)
            else -> {}
        }
    }

    private fun mode(mode: Int, on: Boolean) {
        when (mode) {
            7 -> autowrap = on
            47, 1047, 1049 -> alternate(on, mode == 1049)
        }
    }

    private fun alternate(on: Boolean, cursor: Boolean) {
        if (on && saved == null) {
            if (cursor) saveCursor()
            saved = main
            main = MutableList(rows) { Line(cols).also { line -> line.clear(0, cols, DEFAULT) } }
        } else if (!on && saved != null) {
            main = saved!!
            saved = null
            if (cursor) restoreCursor()
        }
    }

    private fun sgr(raw: String) {
        if (raw.isEmpty()) { resetAttributes(); return }
        // Colons separate a colour's sub-parameters (38:2::r:g:b); semicolons the attributes.
        val groups = raw.split(';')
        var i = 0
        while (i < groups.size) {
            val group = groups[i]
            if (group.contains(':')) {
                val parts = group.split(':').map { it.toIntOrNull() }
                when (parts[0]) {
                    38, 48 -> colour(parts.drop(1).let { rest ->
                        // 38:2::r:g:b carries a colour space id; 38:2:r:g:b doesn't.
                        if (rest.firstOrNull() == 2 && rest.size >= 5) listOf(2) + rest.takeLast(3) else rest
                    })?.let { if (parts[0] == 38) fg = it else bg = it }
                    58 -> {}
                    else -> attribute(parts[0] ?: 0)
                }
                i++
                continue
            }
            val code = group.toIntOrNull() ?: 0
            if (code == 38 || code == 48) {
                val rest = groups.drop(i + 1).map { it.toIntOrNull() }
                val used = if (rest.firstOrNull() == 5) 2 else if (rest.firstOrNull() == 2) 4 else 1
                colour(rest.take(used))?.let { if (code == 38) fg = it else bg = it }
                i += 1 + used
                continue
            }
            attribute(code)
            i++
        }
    }

    private fun colour(spec: List<Int?>): Int? = when (spec.firstOrNull()) {
        5 -> spec.getOrNull(1)?.let { palette(it.coerceIn(0, 255)) }
        2 -> if (spec.size >= 4) (0xFF shl 24) or ((spec[1] ?: 0).coerceIn(0, 255) shl 16) or
            ((spec[2] ?: 0).coerceIn(0, 255) shl 8) or (spec[3] ?: 0).coerceIn(0, 255) else null
        else -> null
    }

    private fun attribute(code: Int) {
        when (code) {
            0 -> resetAttributes()
            1 -> bold = true
            22 -> bold = false
            7 -> inverse = true
            27 -> inverse = false
            in 30..37 -> fg = palette(code - 30)
            39 -> fg = DEFAULT
            in 40..47 -> bg = palette(code - 40)
            49 -> bg = DEFAULT
            in 90..97 -> fg = palette(code - 90 + 8)
            in 100..107 -> bg = palette(code - 100 + 8)
        }
    }

    private fun resetAttributes() { fg = DEFAULT; bg = DEFAULT; bold = false; inverse = false }

    private fun put(c: Int) {
        val width = charWidth(c)
        if (width == 0) return
        if (wrapPending) {
            if (autowrap) { cursorX = 0; lineFeed() }
            wrapPending = false
        }
        if (width == 2 && cursorX == cols - 1) {
            if (!autowrap) return
            main[cursorY].clear(cursorX, cols, bg)
            cursorX = 0; lineFeed()
        }
        val line = main[cursorY]
        val (f, b) = if (inverse) (if (bg == DEFAULT) INVERSE_FG else bg) to (if (fg == DEFAULT) INVERSE_BG else fg) else fg to bg
        line.chars[cursorX] = c; line.fg[cursorX] = f; line.bg[cursorX] = b; line.bold[cursorX] = bold
        if (width == 2) {
            line.chars[cursorX + 1] = WIDE_TAIL; line.fg[cursorX + 1] = f; line.bg[cursorX + 1] = b; line.bold[cursorX + 1] = bold
        }
        if (cursorX + width >= cols) {
            cursorX = cols - 1
            wrapPending = true
        } else {
            cursorX += width
        }
    }

    private fun lineFeed() {
        wrapPending = false
        if (cursorY == bottom) scrollUp(top, bottom) else if (cursorY < rows - 1) cursorY++
    }

    private fun reverseIndex() {
        wrapPending = false
        if (cursorY == top) scrollDown(top, bottom) else if (cursorY > 0) cursorY--
    }

    private fun scrollUp(from: Int, to: Int) {
        main.removeAt(from)
        main.add(to, Line(cols).also { it.clear(0, cols, bg) })
    }

    private fun scrollDown(from: Int, to: Int) {
        main.removeAt(to)
        main.add(from, Line(cols).also { it.clear(0, cols, bg) })
    }

    private fun moveTo(x: Int, y: Int) {
        cursorX = x.coerceIn(0, cols - 1)
        cursorY = y.coerceIn(0, rows - 1)
        wrapPending = false
    }

    private fun eraseDisplay(mode: Int) {
        when (mode) {
            0 -> { eraseLine(0); for (y in cursorY + 1 until rows) main[y].clear(0, cols, bg) }
            1 -> { eraseLine(1); for (y in 0 until cursorY) main[y].clear(0, cols, bg) }
            2, 3 -> main.forEach { it.clear(0, cols, bg) }
        }
    }

    private fun eraseLine(mode: Int) {
        val line = main[cursorY]
        when (mode) {
            0 -> line.clear(cursorX, cols, bg)
            1 -> line.clear(0, cursorX + 1, bg)
            2 -> line.clear(0, cols, bg)
        }
        wrapPending = false
    }

    private fun insertChars(n: Int) {
        val line = main[cursorY]
        val count = n.coerceAtMost(cols - cursorX)
        for (x in cols - 1 downTo cursorX + count) line.copyCell(x - count, x)
        line.clear(cursorX, cursorX + count, bg)
        wrapPending = false
    }

    private fun deleteChars(n: Int) {
        val line = main[cursorY]
        val count = n.coerceAtMost(cols - cursorX)
        for (x in cursorX until cols - count) line.copyCell(x + count, x)
        line.clear(cols - count, cols, bg)
        wrapPending = false
    }

    private fun saveCursor() { savedCursor = intArrayOf(cursorX, cursorY) }

    private fun restoreCursor() { moveTo(savedCursor[0], savedCursor[1]) }

    private fun reset() {
        main = MutableList(rows) { Line(cols) }
        saved = null
        top = 0; bottom = rows - 1
        autowrap = true
        resetAttributes()
        moveTo(0, 0)
    }

    /** The screen as plain text, one string per row, trailing blanks removed (for tests and speech). */
    fun text(): List<String> = main.map { line ->
        buildString {
            for (c in line.chars) when (c) {
                0 -> append(' ')
                WIDE_TAIL -> {}
                else -> appendCodePoint(c)
            }
        }.trimEnd()
    }

    companion object {
        const val DEFAULT = 0
        const val WIDE_TAIL = -1
        const val MAX_SIZE = 500
        private const val INVERSE_FG = 0xFF0D1117.toInt()
        private const val INVERSE_BG = 0xFFE6EDF3.toInt()
        private const val GROUND = 0
        private const val ESCAPE = 1
        private const val CHARSET = 2
        private const val CSI = 3
        private const val OSC = 4
        private const val STRING = 5
        private const val STRING_END = 6

        private val BASE = intArrayOf(
            0x000000, 0xCD3131, 0x0DBC79, 0xE5E510, 0x2472C8, 0xBC3FBC, 0x11A8CD, 0xE5E5E5,
            0x666666, 0xF14C4C, 0x23D18B, 0xF5F543, 0x3B8EEA, 0xD670D6, 0x29B8DB, 0xFFFFFF,
        )

        /** xterm's 256 colours, opaque. */
        fun palette(index: Int): Int {
            val rgb = when {
                index < 16 -> BASE[index]
                index < 232 -> {
                    val i = index - 16
                    val level = { v: Int -> if (v == 0) 0 else 55 + v * 40 }
                    (level(i / 36) shl 16) or (level((i / 6) % 6) shl 8) or level(i % 6)
                }
                else -> (8 + (index - 232) * 10).let { (it shl 16) or (it shl 8) or it }
            }
            return (0xFF shl 24) or rgb
        }

        /** 0 for combining marks, 2 for East Asian wide characters and emoji, else 1. */
        fun charWidth(c: Int): Int = when {
            c in 0x0300..0x036F || c in 0x200B..0x200F || c == 0xFE0F || c in 0x20D0..0x20FF -> 0
            c in 0x1100..0x115F || c in 0x2E80..0xA4CF || c in 0xAC00..0xD7A3 || c in 0xF900..0xFAFF ||
                c in 0xFE30..0xFE4F || c in 0xFF00..0xFF60 || c in 0xFFE0..0xFFE6 ||
                c in 0x1F300..0x1F64F || c in 0x1F900..0x1F9FF || c in 0x20000..0x3FFFD -> 2
            else -> 1
        }
    }
}
