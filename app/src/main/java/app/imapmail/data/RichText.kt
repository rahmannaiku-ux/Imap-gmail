package app.imapmail.data

/**
 * Lightweight formatting for composing mail. The message is typed as plain text with a few markers:
 *
 *     **bold**    __italic__    [link text](https://example.com)    "- " at the start of a line = bullet
 *
 * Lines starting with "> " are quoted text (replies). When a message uses any bold, italic or link it is sent
 * as multipart/alternative: a plain-text part with the markers removed, and an HTML part. A message without
 * any of them is sent as plain text exactly as before.
 */
object RichText {

    private val LINK = Regex("""\[([^\]\n]+)]\((https?://[^)\s]+)\)""")
    private val BOLD = Regex("""\*\*(?=\S)(.+?)(?<=\S)\*\*""")
    private val ITALIC = Regex("""__(?=\S)(.+?)(?<=\S)__""")
    private val TOKEN = Regex("""\[([^\]\n]+)]\((https?://[^)\s]+)\)|https?://[^\s<>"]+""")

    fun hasFormatting(markup: String): Boolean =
        LINK.containsMatchIn(markup) || BOLD.containsMatchIn(markup) || ITALIC.containsMatchIn(markup)

    // ------------------------------------------------------------------ plain text

    fun toPlain(markup: String): String {
        var t = LINK.replace(markup) { m ->
            val text = m.groupValues[1]
            val url = m.groupValues[2]
            if (text == url) url else "$text ($url)"
        }
        t = BOLD.replace(t) { it.groupValues[1] }
        t = ITALIC.replace(t) { it.groupValues[1] }
        return t
    }

    // ------------------------------------------------------------------------ html

    private fun esc(s: String): String = buildString(s.length + 8) {
        for (c in s) when (c) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            else -> append(c)
        }
    }

    /** Bold and italic inside a piece of text that contains no links. */
    private fun emphasis(raw: String): String {
        var t = esc(raw)
        t = BOLD.replace(t) { "<b>${it.groupValues[1]}</b>" }
        t = ITALIC.replace(t) { "<i>${it.groupValues[1]}</i>" }
        return t
    }

    private fun inline(line: String): String {
        val sb = StringBuilder()
        var last = 0
        for (m in TOKEN.findAll(line)) {
            sb.append(emphasis(line.substring(last, m.range.first)))
            if (m.groupValues[2].isNotEmpty()) {
                sb.append("<a href=\"").append(esc(m.groupValues[2])).append("\">").append(emphasis(m.groupValues[1])).append("</a>")
            } else {
                // A bare web address. Trailing punctuation belongs to the sentence, not the address.
                var url = m.value
                var tail = ""
                while (url.isNotEmpty() && url.last() in ".,;:!?)") { tail = url.last() + tail; url = url.dropLast(1) }
                sb.append("<a href=\"").append(esc(url)).append("\">").append(esc(url)).append("</a>").append(esc(tail))
            }
            last = m.range.last + 1
        }
        sb.append(emphasis(line.substring(last)))
        return sb.toString()
    }

    private fun block(lines: List<String>): String {
        val sb = StringBuilder()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            when {
                line.startsWith(">") -> {
                    val quoted = mutableListOf<String>()
                    while (i < lines.size && lines[i].startsWith(">")) {
                        quoted += lines[i].removePrefix(">").removePrefix(" ")
                        i++
                    }
                    sb.append("<blockquote style=\"margin:0 0 0 .8ex;border-left:2px solid #ccc;padding-left:1ex;color:#555\">")
                        .append(block(quoted)).append("</blockquote>")
                }
                line.startsWith("- ") -> {
                    sb.append("<ul style=\"margin:0;padding-left:1.4em\">")
                    while (i < lines.size && lines[i].startsWith("- ")) {
                        sb.append("<li>").append(inline(lines[i].removePrefix("- "))).append("</li>")
                        i++
                    }
                    sb.append("</ul>")
                }
                else -> {
                    sb.append(inline(line)).append("<br>")
                    i++
                }
            }
        }
        return sb.toString()
    }

    fun toHtml(markup: String): String {
        val lines = markup.replace("\r\n", "\n").replace('\r', '\n').trimEnd('\n').split("\n")
        return "<div style=\"font-family:Arial,Helvetica,sans-serif;font-size:14px;line-height:1.5\">" +
            block(lines) + "</div>"
    }

    // ------------------------------------------------------ highlighting in the editor

    enum class Kind { MARKER, BOLD, ITALIC, LINK_TEXT, LINK_URL }

    /** A styled stretch of the typed text, [start] inclusive and [end] exclusive. */
    data class Span(val start: Int, val end: Int, val kind: Kind)

    /** Where the markers and formatted text are, so the editor can show bold as bold and dim the markers. */
    fun spans(text: String): List<Span> {
        val out = mutableListOf<Span>()
        for (m in LINK.findAll(text)) {
            val textRange = m.groups[1]!!.range
            val urlRange = m.groups[2]!!.range
            out += Span(m.range.first, textRange.first, Kind.MARKER)                         // [
            out += Span(textRange.first, textRange.last + 1, Kind.LINK_TEXT)
            out += Span(textRange.last + 1, urlRange.first, Kind.MARKER)                     // ](
            out += Span(urlRange.first, urlRange.last + 1, Kind.LINK_URL)
            out += Span(urlRange.last + 1, m.range.last + 1, Kind.MARKER)                    // )
        }
        for (m in BOLD.findAll(text)) {
            out += Span(m.range.first, m.range.first + 2, Kind.MARKER)
            out += Span(m.range.first + 2, m.range.last - 1, Kind.BOLD)
            out += Span(m.range.last - 1, m.range.last + 1, Kind.MARKER)
        }
        for (m in ITALIC.findAll(text)) {
            out += Span(m.range.first, m.range.first + 2, Kind.MARKER)
            out += Span(m.range.first + 2, m.range.last - 1, Kind.ITALIC)
            out += Span(m.range.last - 1, m.range.last + 1, Kind.MARKER)
        }
        return out.filter { it.end > it.start }
    }

    // --------------------------------------------------- toolbar edits (pure functions)

    /** Result of a toolbar button: the new text and where the selection should be. */
    data class Edit(val text: String, val selStart: Int, val selEnd: Int)

    /**
     * Puts [marker] around the selection ("**" for bold, "__" for italic). If the selection is already wrapped
     * in it, takes the markers off again. With nothing selected, inserts the pair and puts the cursor between.
     */
    fun toggleWrap(text: String, selStart: Int, selEnd: Int, marker: String): Edit {
        val a = minOf(selStart, selEnd).coerceIn(0, text.length)
        val b = maxOf(selStart, selEnd).coerceIn(0, text.length)
        val m = marker.length
        if (a >= m && b + m <= text.length && text.substring(a - m, a) == marker && text.substring(b, b + m) == marker) {
            return Edit(text.removeRange(b, b + m).removeRange(a - m, a), a - m, b - m)
        }
        if (b - a >= 2 * m && text.substring(a, a + m) == marker && text.substring(b - m, b) == marker) {
            return Edit(text.removeRange(b - m, b).removeRange(a, a + m), a, b - 2 * m)
        }
        return Edit(text.substring(0, a) + marker + text.substring(a, b) + marker + text.substring(b), a + m, b + m)
    }

    /** Turns the selection (or [fallbackText] when nothing is selected) into a link to [url]. */
    fun insertLink(text: String, selStart: Int, selEnd: Int, url: String, fallbackText: String? = null): Edit {
        val a = minOf(selStart, selEnd).coerceIn(0, text.length)
        val b = maxOf(selStart, selEnd).coerceIn(0, text.length)
        val label = text.substring(a, b).ifBlank { fallbackText ?: url }.replace("]", ")").replace("[", "(")
        val link = "[$label]($url)"
        return Edit(text.substring(0, a) + link + text.substring(b), a + link.length, a + link.length)
    }

    /** Makes every line touched by the selection a bullet, or removes the bullets if they all already are. */
    fun toggleBullets(text: String, selStart: Int, selEnd: Int): Edit {
        val a = minOf(selStart, selEnd).coerceIn(0, text.length)
        val b = maxOf(selStart, selEnd).coerceIn(0, text.length)
        val from = text.lastIndexOf('\n', a - 1).let { if (it < 0) 0 else it + 1 }
        val to = text.indexOf('\n', b).let { if (it < 0) text.length else it }
        val lines = text.substring(from, to).split("\n")
        val allBullets = lines.all { it.startsWith("- ") }
        val changed = lines.joinToString("\n") { if (allBullets) it.removePrefix("- ") else if (it.startsWith("- ")) it else "- $it" }
        val newText = text.substring(0, from) + changed + text.substring(to)
        return Edit(newText, from, from + changed.length)
    }
}
