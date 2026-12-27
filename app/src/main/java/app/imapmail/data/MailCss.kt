package app.imapmail.data

internal class Compound(val tag: String?, val id: String?, val classes: List<String>)

/** combinators[i] sits between compounds[i] and compounds[i + 1]: ' ' (descendant) or '>' (child). */
internal class Selector(val compounds: List<Compound>, val combinators: List<Char>) {
    val specificity: Int = compounds.sumOf { c ->
        (if (c.id != null) 100 else 0) + c.classes.size * 10 + (if (c.tag != null) 1 else 0)
    }
}

internal class CssRule(
    val selector: Selector,
    val decls: List<Pair<String, String>>,
    val important: Set<String>,
    val order: Int,
)

/**
 * The subset of CSS that matters for email: type/class/id selectors with descendant and child
 * combinators, inline style attributes, !important, and value parsers for colours and lengths.
 * Anything it does not understand (media queries, pseudo-classes, attribute selectors) is skipped.
 */
internal object MailCss {

    // ------------------------------------------------------------------ declarations

    private fun splitTopLevel(s: String, sep: Char): List<String> {
        val out = ArrayList<String>()
        var depth = 0
        var quote = 0.toChar()
        var start = 0
        for (i in s.indices) {
            val c = s[i]
            when {
                quote != 0.toChar() -> if (c == quote) quote = 0.toChar()
                c == '"' || c == '\'' -> quote = c
                c == '(' -> depth++
                c == ')' -> if (depth > 0) depth--
                c == sep && depth == 0 -> { out += s.substring(start, i); start = i + 1 }
            }
        }
        out += s.substring(start)
        return out
    }

    /** Parses "a:b; c:d !important" into ordered pairs plus the set of important property names. */
    fun parseDeclarations(text: String): Pair<List<Pair<String, String>>, Set<String>> {
        val decls = ArrayList<Pair<String, String>>()
        val important = HashSet<String>()
        for (part in splitTopLevel(text, ';')) {
            val colon = part.indexOf(':')
            if (colon <= 0) continue
            val prop = part.substring(0, colon).trim().lowercase()
            var value = part.substring(colon + 1).trim()
            val bang = value.lastIndexOf('!')
            if (bang >= 0 && value.substring(bang + 1).trim().equals("important", ignoreCase = true)) {
                important += prop
                value = value.substring(0, bang).trim()
            }
            if (prop.isNotEmpty() && value.isNotEmpty()) decls += prop to value
        }
        return decls to important
    }

    // ------------------------------------------------------------------ style sheets

    private val COMMENT = Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL)

    fun parseSheet(cssText: String, startOrder: Int = 0): List<CssRule> {
        val css = COMMENT.replace(cssText, "")
        val rules = ArrayList<CssRule>()
        var i = 0
        var order = startOrder
        val n = css.length
        while (i < n) {
            while (i < n && css[i].isWhitespace()) i++
            if (i >= n) break
            if (css[i] == '@') {
                // At-rules (@media, @font-face, @import, ...) are skipped entirely.
                val semi = css.indexOf(';', i)
                val brace = css.indexOf('{', i)
                if (brace < 0 || (semi in 0 until brace)) { i = if (semi < 0) n else semi + 1; continue }
                var depth = 0
                var j = brace
                while (j < n) {
                    if (css[j] == '{') depth++ else if (css[j] == '}') { depth--; if (depth == 0) break }
                    j++
                }
                i = j + 1
                continue
            }
            val open = css.indexOf('{', i)
            if (open < 0) break
            val close = css.indexOf('}', open)
            val bodyEnd = if (close < 0) n else close
            val selectorText = css.substring(i, open)
            val (decls, important) = parseDeclarations(css.substring(open + 1, bodyEnd))
            i = if (close < 0) n else close + 1
            if (decls.isEmpty()) continue
            for (selText in selectorText.split(',')) {
                val sel = parseSelector(selText.trim()) ?: continue
                rules += CssRule(sel, decls, important, order++)
            }
        }
        return rules
    }

    private fun parseCompound(s: String): Compound? {
        var tag: String? = null
        var id: String? = null
        val classes = ArrayList<String>()
        var i = 0
        val n = s.length
        fun ident(): String {
            val st = i
            while (i < n && (s[i].isLetterOrDigit() || s[i] == '-' || s[i] == '_')) i++
            return s.substring(st, i)
        }
        if (i < n && s[i] == '*') i++
        else if (i < n && (s[i].isLetter())) tag = ident().lowercase()
        while (i < n) {
            when (s[i]) {
                '.' -> { i++; val c = ident(); if (c.isEmpty()) return null; classes += c.lowercase() }
                '#' -> { i++; val d = ident(); if (d.isEmpty()) return null; id = d }
                else -> return null // pseudo-classes, attribute selectors, etc.
            }
        }
        return Compound(tag, id, classes)
    }

    fun parseSelector(text: String): Selector? {
        if (text.isEmpty() || text.any { it == '[' || it == ':' || it == '+' || it == '~' || it == '(' }) return null
        val compounds = ArrayList<Compound>()
        val combinators = ArrayList<Char>()
        val spaced = text.replace(">", " > ")
        var pendingChild = false
        for (tok in spaced.split(' ', '\t', '\n', '\r')) {
            if (tok.isEmpty()) continue
            if (tok == ">") { pendingChild = true; continue }
            val c = parseCompound(tok) ?: return null
            if (compounds.isNotEmpty()) combinators += if (pendingChild) '>' else ' '
            compounds += c
            pendingChild = false
        }
        return if (compounds.isEmpty()) null else Selector(compounds, combinators)
    }

    private fun compoundMatches(c: Compound, el: El): Boolean {
        if (c.tag != null && c.tag != el.name) return false
        if (c.id != null && c.id != el.id) return false
        for (cl in c.classes) if (cl !in el.classes) return false
        return true
    }

    fun matches(sel: Selector, el: El): Boolean {
        var idx = sel.compounds.size - 1
        if (!compoundMatches(sel.compounds[idx], el)) return false
        var cur: El = el
        while (idx > 0) {
            val comb = sel.combinators[idx - 1]
            val want = sel.compounds[idx - 1]
            var p = cur.parent
            if (comb == '>') {
                if (p == null || p.name == "#root" || !compoundMatches(want, p)) return false
                cur = p
            } else {
                while (p != null && p.name != "#root" && !compoundMatches(want, p)) p = p.parent
                if (p == null || p.name == "#root") return false
                cur = p
            }
            idx--
        }
        return true
    }

    // ------------------------------------------------------------------ colours

    private val NAMED = mapOf(
        "black" to 0x000000, "white" to 0xFFFFFF, "red" to 0xFF0000, "green" to 0x008000, "blue" to 0x0000FF,
        "gray" to 0x808080, "grey" to 0x808080, "silver" to 0xC0C0C0, "maroon" to 0x800000, "purple" to 0x800080,
        "fuchsia" to 0xFF00FF, "magenta" to 0xFF00FF, "lime" to 0x00FF00, "olive" to 0x808000, "navy" to 0x000080,
        "teal" to 0x008080, "aqua" to 0x00FFFF, "cyan" to 0x00FFFF, "yellow" to 0xFFFF00, "orange" to 0xFFA500,
        "whitesmoke" to 0xF5F5F5, "lightgray" to 0xD3D3D3, "lightgrey" to 0xD3D3D3, "darkgray" to 0xA9A9A9,
        "darkgrey" to 0xA9A9A9, "dimgray" to 0x696969, "gainsboro" to 0xDCDCDC, "ghostwhite" to 0xF8F8FF,
        "snow" to 0xFFFAFA, "ivory" to 0xFFFFF0, "beige" to 0xF5F5DC, "crimson" to 0xDC143C, "orangered" to 0xFF4500,
        "tomato" to 0xFF6347, "gold" to 0xFFD700, "pink" to 0xFFC0CB, "brown" to 0xA52A2A, "indigo" to 0x4B0082,
        "violet" to 0xEE82EE, "darkblue" to 0x00008B, "darkgreen" to 0x006400, "darkred" to 0x8B0000,
        "dodgerblue" to 0x1E90FF, "royalblue" to 0x4169E1, "steelblue" to 0x4682B4, "skyblue" to 0x87CEEB,
        "lightblue" to 0xADD8E6, "lightgreen" to 0x90EE90, "limegreen" to 0x32CD32, "forestgreen" to 0x228B22,
        "slategray" to 0x708090, "slategrey" to 0x708090, "coral" to 0xFF7F50, "salmon" to 0xFA8072,
        "khaki" to 0xF0E68C, "lavender" to 0xE6E6FA, "aliceblue" to 0xF0F8FF, "azure" to 0xF0FFFF,
    )

    private fun clamp255(v: Double) = Math.round(v.coerceIn(0.0, 255.0)).toInt()

    private fun component(s: String): Double {
        val t = s.trim()
        return if (t.endsWith("%")) (t.dropLast(1).toDoubleOrNull() ?: 0.0) * 2.55 else t.toDoubleOrNull() ?: 0.0
    }

    private fun alphaOf(s: String?): Int {
        if (s == null) return 255
        val t = s.trim()
        val v = if (t.endsWith("%")) (t.dropLast(1).toDoubleOrNull() ?: 100.0) / 100.0 else t.toDoubleOrNull() ?: 1.0
        return clamp255(v * 255)
    }

    private fun hslToRgb(h: Double, s: Double, l: Double): Int {
        val hh = ((h % 360) + 360) % 360 / 360.0
        val q = if (l < 0.5) l * (1 + s) else l + s - l * s
        val p = 2 * l - q
        fun f(tIn: Double): Int {
            var t = tIn
            if (t < 0) t += 1; if (t > 1) t -= 1
            val v = when {
                t < 1.0 / 6 -> p + (q - p) * 6 * t
                t < 1.0 / 2 -> q
                t < 2.0 / 3 -> p + (q - p) * (2.0 / 3 - t) * 6
                else -> p
            }
            return clamp255(v * 255)
        }
        return (f(hh + 1.0 / 3) shl 16) or (f(hh) shl 8) or f(hh - 1.0 / 3)
    }

    /** Parses a CSS/HTML colour into 0xAARRGGBB. Null means "not a colour"; alpha 0 means transparent. */
    fun parseColor(raw: String?): Int? {
        val v = raw?.trim()?.lowercase() ?: return null
        if (v.isEmpty()) return null
        if (v == "transparent") return 0
        if (v.startsWith("#")) {
            val h = v.substring(1)
            if (!h.all { it in '0'..'9' || it in 'a'..'f' }) return null
            return when (h.length) {
                3 -> { val r = h[0].digitToInt(16); val g = h[1].digitToInt(16); val b = h[2].digitToInt(16)
                    (0xFF shl 24) or (r * 17 shl 16) or (g * 17 shl 8) or (b * 17) }
                4 -> { val r = h[0].digitToInt(16); val g = h[1].digitToInt(16); val b = h[2].digitToInt(16); val a = h[3].digitToInt(16)
                    (a * 17 shl 24) or (r * 17 shl 16) or (g * 17 shl 8) or (b * 17) }
                6 -> (0xFF shl 24) or h.toInt(16)
                8 -> ((h.substring(6).toInt(16)) shl 24) or h.substring(0, 6).toInt(16)
                else -> null
            }
        }
        val open = v.indexOf('(')
        if (open > 0 && v.endsWith(")")) {
            val fn = v.substring(0, open).trim()
            val args = v.substring(open + 1, v.length - 1).replace("/", " ").replace(",", " ")
                .split(' ', '\t').filter { it.isNotEmpty() }
            if ((fn == "rgb" || fn == "rgba") && args.size >= 3) {
                return (alphaOf(args.getOrNull(3)) shl 24) or (clamp255(component(args[0])) shl 16) or
                    (clamp255(component(args[1])) shl 8) or clamp255(component(args[2]))
            }
            if ((fn == "hsl" || fn == "hsla") && args.size >= 3) {
                val h = args[0].removeSuffix("deg").toDoubleOrNull() ?: 0.0
                val s = (args[1].removeSuffix("%").toDoubleOrNull() ?: 0.0) / 100
                val l = (args[2].removeSuffix("%").toDoubleOrNull() ?: 0.0) / 100
                return (alphaOf(args.getOrNull(3)) shl 24) or hslToRgb(h, s, l)
            }
            return null
        }
        // Legacy bgcolor/color attributes may omit the '#'.
        if (v.length == 6 && v.all { it in '0'..'9' || it in 'a'..'f' }) return (0xFF shl 24) or v.toInt(16)
        return NAMED[v]?.let { (0xFF shl 24) or it }
    }

    /** The first token of a shorthand that parses as a colour (kept as text so no byte order is lost). */
    fun firstColorToken(value: String): String? {
        for (tok in splitTopLevel(value.trim(), ' ')) {
            if (tok.isBlank()) continue
            if (parseColor(tok) != null) return tok
        }
        return null
    }

    /** Pulls the first colour out of a shorthand such as "url(x) #fff no-repeat" or "1px solid red". */
    fun firstColor(value: String): Int? {
        for (tok in splitTopLevel(value.trim(), ' ')) {
            if (tok.isBlank()) continue
            parseColor(tok)?.let { return it }
        }
        return null
    }

    // ------------------------------------------------------------------ lengths

    /** Parses a length into px. [emPx] is the font size used for em/ex/%; percentages return null. */
    fun parseLength(raw: String?, emPx: Float): Float? {
        val v = raw?.trim()?.lowercase() ?: return null
        if (v.isEmpty() || v == "auto" || v.endsWith("%")) return null
        val m = Regex("^(-?[0-9]*\\.?[0-9]+)([a-z]*)$").matchEntire(v) ?: return null
        val num = m.groupValues[1].toFloatOrNull() ?: return null
        return when (m.groupValues[2]) {
            "", "px" -> num
            "pt" -> num * 4f / 3f
            "pc" -> num * 16f
            "in" -> num * 96f
            "cm" -> num * 37.8f
            "mm" -> num * 3.78f
            "em", "rem" -> num * emPx
            "ex" -> num * emPx * 0.5f
            else -> null
        }
    }

    fun parsePercent(raw: String?): Float? {
        val v = raw?.trim() ?: return null
        if (!v.endsWith("%")) return null
        return v.dropLast(1).trim().toFloatOrNull()
    }

    /** Splits a 1-4 value box shorthand into (top, right, bottom, left) raw strings. */
    fun boxValues(value: String): List<String>? {
        val parts = splitTopLevel(value.trim(), ' ').filter { it.isNotBlank() }
        return when (parts.size) {
            1 -> listOf(parts[0], parts[0], parts[0], parts[0])
            2 -> listOf(parts[0], parts[1], parts[0], parts[1])
            3 -> listOf(parts[0], parts[1], parts[2], parts[1])
            4 -> parts
            else -> null
        }
    }

    // ------------------------------------------------------------------ colour maths

    private fun lin(c: Int): Double {
        val s = c / 255.0
        return if (s <= 0.03928) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4)
    }

    fun luminance(argb: Int): Double =
        0.2126 * lin((argb shr 16) and 0xFF) + 0.7152 * lin((argb shr 8) and 0xFF) + 0.0722 * lin(argb and 0xFF)

    fun contrast(a: Int, b: Int): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    /** Composites [fg] (with its alpha) over the opaque colour [bg]. */
    fun blend(fg: Int, bg: Int): Int {
        val a = (fg ushr 24) and 0xFF
        if (a == 255) return fg
        if (a == 0) return bg
        fun ch(shift: Int): Int {
            val f = (fg shr shift) and 0xFF
            val b = (bg shr shift) and 0xFF
            return (f * a + b * (255 - a)) / 255
        }
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }
}
