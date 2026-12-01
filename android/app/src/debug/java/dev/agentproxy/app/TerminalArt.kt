package dev.agentproxy.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface

/**
 * Draws a terminal screen as the car's now-playing artwork. Android Auto shows artwork square and
 * small, so this is the bottom of the screen (where an agent's prompt and latest output are), with
 * long rows wrapped to a width that stays legible, rather than the whole screen shrunk.
 *
 * RGB_565 and SIZE keep the bitmap well under the binder limit media metadata travels through.
 */
internal object TerminalArt {
    const val SIZE = 600
    private const val WRAP = 46
    private const val PADDING = 12
    private const val BACKGROUND = 0xFF0D1117.toInt()
    private const val FOREGROUND = 0xFFE6EDF3.toInt()

    /** A row segment to draw: cells from..until of one screen line. */
    private data class Visual(val line: TerminalScreen.Line, val from: Int, val until: Int)

    fun render(screen: TerminalScreen): Bitmap {
        val (bitmap, canvas, paint) = start()
        val cell = (SIZE - 2 * PADDING) / WRAP.toFloat()
        paint.textSize = cell / (paint.measureText("M") / paint.textSize)
        val lineHeight = paint.fontSpacing
        val fit = ((SIZE - 2 * PADDING) / lineHeight).toInt()
        val visuals = visualLines(screen).takeLast(fit)
        val metrics = paint.fontMetrics
        visuals.forEachIndexed { row, visual ->
            val top = PADDING + row * lineHeight
            val baseline = top - metrics.ascent
            for (x in visual.from until visual.until) {
                val left = PADDING + (x - visual.from) * cell
                val bg = visual.line.bg[x]
                val c = visual.line.chars[x]
                if (bg != TerminalScreen.DEFAULT) {
                    paint.color = bg
                    val width = if (c != TerminalScreen.WIDE_TAIL && x + 1 < visual.until &&
                        visual.line.chars[x + 1] == TerminalScreen.WIDE_TAIL) 2 else 1
                    canvas.drawRect(left, top, left + cell * width + 0.5f, top + lineHeight + 0.5f, paint)
                }
                if (c <= 0 || c == ' '.code) continue
                paint.color = visual.line.fg[x].takeIf { it != TerminalScreen.DEFAULT } ?: FOREGROUND
                paint.isFakeBoldText = visual.line.bold[x]
                canvas.drawText(String(Character.toChars(c)), left, baseline, paint)
                paint.isFakeBoldText = false
            }
        }
        return bitmap
    }

    /** A message where the screen would be: connecting, no terminal, sign in. */
    fun message(text: String): Bitmap {
        val (bitmap, canvas, paint) = start()
        paint.textSize = 30f
        paint.color = FOREGROUND
        paint.textAlign = Paint.Align.CENTER
        val words = text.split(' ')
        val lines = mutableListOf<String>()
        var current = ""
        for (word in words) {
            val next = if (current.isEmpty()) word else "$current $word"
            if (paint.measureText(next) > SIZE - 4 * PADDING && current.isNotEmpty()) { lines += current; current = word } else current = next
        }
        if (current.isNotEmpty()) lines += current
        val start = SIZE / 2f - (lines.size - 1) * paint.fontSpacing / 2
        lines.forEachIndexed { i, line -> canvas.drawText(line, SIZE / 2f, start + i * paint.fontSpacing, paint) }
        return bitmap
    }

    private fun start(): Triple<Bitmap, Canvas, Paint> {
        val bitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.RGB_565)
        val canvas = Canvas(bitmap)
        canvas.drawColor(BACKGROUND)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply { typeface = Typeface.MONOSPACE }
        return Triple(bitmap, canvas, paint)
    }

    /** Rows down to the cursor or the last one with something on it, each wrapped at WRAP cells. */
    private fun visualLines(screen: TerminalScreen): List<Visual> {
        val lines = screen.lines
        val last = maxOf(screen.cursorY, lines.indexOfLast { used(it) > 0 })
        val visuals = mutableListOf<Visual>()
        for (y in 0..last.coerceAtMost(lines.size - 1)) {
            val line = lines[y]
            val end = used(line)
            if (end == 0) { visuals += Visual(line, 0, 0); continue }
            var from = 0
            while (from < end) {
                var until = (from + WRAP).coerceAtMost(end)
                // Don't split a wide character from its right half.
                if (until < end && line.chars[until] == TerminalScreen.WIDE_TAIL) until--
                if (until <= from) until = from + 1
                visuals += Visual(line, from, until)
                from = until
            }
        }
        return visuals
    }

    /** How many cells of the line hold something: text, or a coloured background. */
    private fun used(line: TerminalScreen.Line): Int {
        for (x in line.chars.size - 1 downTo 0) {
            if ((line.chars[x] != 0 && line.chars[x] != ' '.code) || line.bg[x] != TerminalScreen.DEFAULT) return x + 1
        }
        return 0
    }
}
