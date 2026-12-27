package app.imapmail.data

/**
 * Turns email HTML into a small tree of native blocks (paragraphs, images, boxes, tables) that the
 * Compose layer draws directly. There is no WebView anywhere in the display path.
 *
 * Pure Kotlin so it is unit-tested on a plain JVM. Lengths are CSS px (1 px == 1 dp on screen).
 * Colours are 0xAARRGGBB and already resolved against the background they are drawn on, so dark and
 * light themes stay readable without recolouring the whole message.
 */
object MailLayout {

    // ================================================================== model

    class Run(
        val text: String,
        val bold: Boolean,
        val italic: Boolean,
        val underline: Boolean,
        val strike: Boolean,
        val color: Int,
        /** Highlight behind this run, or 0 for none. */
        val background: Int,
        val sizePx: Float,
        val mono: Boolean,
        val href: String?,
    )

    class Edge(val widthPx: Float, val color: Int)
    class Border(val left: Edge?, val top: Edge?, val right: Edge?, val bottom: Edge?)

    sealed class Block {
        var spaceBefore: Float = 0f
        var spaceAfter: Float = 0f
    }

    /** align: 0 = start, 1 = center, 2 = end */
    class Para(val runs: List<Run>, val align: Int, val lineHeightPx: Float) : Block()

    class Img(
        val src: String,
        val widthPx: Float?,
        val heightPx: Float?,
        val widthPct: Float?,
        val alt: String,
        val href: String?,
        val align: Int,
    ) : Block()

    class Rule(val color: Int) : Block()

    class TCell(val box: Box, val weight: Float, val valign: Int)
    class TRow(val cells: List<TCell>, val horizontal: Boolean)

    class Box(
        val children: List<Block>,
        /** When non-null this box is a table and [children] is empty. */
        val rows: List<TRow>?,
        val background: Int,
        val padLeft: Float,
        val padTop: Float,
        val padRight: Float,
        val padBottom: Float,
        val marginLeft: Float,
        val border: Border?,
        val maxWidthPx: Float?,
        val widthPct: Float?,
        val center: Boolean,
        /** Shrink-wrap (buttons) instead of filling the width. */
        val fit: Boolean,
        val fitAlign: Int,
    ) : Block()

    class Doc(val blocks: List<Block>, val hasRemoteImages: Boolean)

    class Options(
        /** Background of the screen the message is drawn on, and the normal text colour on it. */
        val surface: Int,
        val onSurface: Int,
        /** Quote bars and subtle borders. */
        val muted: Int,
        /** Used to decide whether wide rows fit side by side or must stack. */
        val availableWidthPx: Float = 360f,
        val baseSizePx: Float = 15f,
    )

    private const val LINK_MARK = 0x01000001

    fun build(html: String, opts: Options): Doc {
        val dom = MailDom.parse(html)
        val rules = ArrayList<CssRule>()
        for (sheet in dom.styleSheets) rules += MailCss.parseSheet(sheet, rules.size)
        val builder = Builder(opts, rules)
        return builder.run(dom.root)
    }

    /** Smallest width a block needs; used to decide between side-by-side and stacked table rows. */
    fun minWidth(b: Block): Float = when (b) {
        is Img -> if (b.widthPct != null) 0f else b.widthPx ?: 0f
        is Box -> {
            val inner = if (b.rows != null) {
                b.rows.maxOfOrNull { rowMin(it) } ?: 0f
            } else {
                b.children.maxOfOrNull { minWidth(it) } ?: 0f
            }
            inner + b.padLeft + b.padRight + b.marginLeft +
                (b.border?.left?.widthPx ?: 0f) + (b.border?.right?.widthPx ?: 0f)
        }
        else -> 0f
    }

    private fun rowMin(r: TRow): Float =
        if (r.horizontal) r.cells.sumOf { minWidth(it.box).toDouble() }.toFloat()
        else r.cells.maxOfOrNull { minWidth(it.box) } ?: 0f

    // ================================================================== builder

    private data class St(
        /** Explicit text colour, [LINK_MARK] inside links, or null for "use the default for the background". */
        val color: Int?,
        val size: Float,
        val bold: Boolean,
        val italic: Boolean,
        val underline: Boolean,
        val strike: Boolean,
        val mono: Boolean,
        val pre: Boolean,
        val align: Int,
        val lineHeight: Float?,
        val href: String?,
        /** Opaque colour actually behind the content. */
        val bg: Int,
        /** Highlight painted behind inline text (span/mark backgrounds), 0 for none. */
        val runBg: Int,
    )

    private class Props {
        var bg = 0
        var padT = 0f; var padR = 0f; var padB = 0f; var padL = 0f
        var marT = 0f; var marB = 0f; var marL = 0f
        var center = false
        var widthPx: Float? = null
        var widthPct: Float? = null
        var maxW: Float? = null
        var left: Edge? = null; var top: Edge? = null; var right: Edge? = null; var bottom: Edge? = null
        var display: String? = null
        var hidden = false
        var valign = 0
        var padSet = false
        val border: Border?
            get() = if (left == null && top == null && right == null && bottom == null) null else Border(left, top, right, bottom)
        val hasVisual: Boolean
            get() = bg != 0 || padT != 0f || padR != 0f || padB != 0f || padL != 0f || marL != 0f ||
                border != null || maxW != null || widthPct != null || center
    }

    private val BLOCK_TAGS = setOf(
        "html", "body", "address", "article", "aside", "blockquote", "center", "dd", "details", "div", "dl", "dt",
        "fieldset", "figure", "figcaption", "footer", "form", "h1", "h2", "h3", "h4", "h5", "h6", "header", "li", "main",
        "nav", "ol", "p", "pre", "section", "summary", "ul", "td", "th", "tr", "tbody", "thead", "tfoot", "caption",
    )

    private class Builder(val opts: Options, rules: List<CssRule>) {
        var hasRemote = false
        private val byTag = HashMap<String, ArrayList<CssRule>>()
        private val byClass = HashMap<String, ArrayList<CssRule>>()
        private val byId = HashMap<String, ArrayList<CssRule>>()
        private val universal = ArrayList<CssRule>()
        private val listStack = ArrayList<IntArray>() // [ordered(0/1), counter]
        private var depth = 0

        init {
            for (r in rules) {
                val last = r.selector.compounds.last()
                when {
                    last.id != null -> byId.getOrPut(last.id) { ArrayList() } += r
                    last.classes.isNotEmpty() -> byClass.getOrPut(last.classes[0]) { ArrayList() } += r
                    last.tag != null -> byTag.getOrPut(last.tag) { ArrayList() } += r
                    else -> universal += r
                }
            }
        }

        // ---------------------------------------------------------------- colours

        fun defaultFg(bg: Int): Int = when {
            bg == opts.surface -> opts.onSurface
            MailCss.luminance(bg) > 0.45 -> 0xFF202124.toInt()
            else -> 0xFFE8EAED.toInt()
        }

        fun defaultLink(bg: Int): Int = if (MailCss.luminance(bg) > 0.45) 0xFF1A73E8.toInt() else 0xFF8AB4F8.toInt()

        fun runColor(st: St): Int {
            val bg = if (st.runBg != 0) st.runBg else st.bg
            val c = st.color
            return when {
                c == null -> defaultFg(bg)
                c == LINK_MARK -> defaultLink(bg)
                else -> {
                    val fg = MailCss.blend(c, bg)
                    if (MailCss.contrast(fg, bg) >= 2.2) fg else defaultFg(bg)
                }
            }
        }

        // ---------------------------------------------------------------- styles

        private fun candidates(el: El): List<CssRule> {
            val out = LinkedHashSet<CssRule>()
            byTag[el.name]?.let { out += it }
            for (c in el.classes) byClass[c]?.let { out += it }
            el.id?.let { id -> byId[id]?.let { out += it } }
            out += universal
            return out.filter { MailCss.matches(it.selector, el) }
                .sortedWith(compareBy({ it.selector.specificity }, { it.order }))
        }

        /** Cascade: presentational hints < rules by specificity < inline style < !important rules. */
        private fun declarations(el: El): Map<String, String> {
            val m = LinkedHashMap<String, String>()
            val rulesHere = candidates(el)
            val importantFromRules = HashSet<String>()
            for (r in rulesHere) {
                for ((p, v) in r.decls) expand(m, p, v)
                importantFromRules += r.important
            }
            val inline = el.attrs["style"]
            if (inline != null) {
                val (d, imp) = MailCss.parseDeclarations(inline)
                val before = LinkedHashMap(m)
                for ((p, v) in d) expand(m, p, v)
                for (p in importantFromRules) if (p !in imp) before[p]?.let { m[p] = it } // important rule beats inline
            }
            return m
        }

        /** Expands shorthands into longhands, writing into [m]. */
        private fun expand(m: MutableMap<String, String>, prop: String, value: String) {
            when (prop) {
                "padding", "margin" -> MailCss.boxValues(value)?.let { v ->
                    m["$prop-top"] = v[0]; m["$prop-right"] = v[1]; m["$prop-bottom"] = v[2]; m["$prop-left"] = v[3]
                }
                "border" -> for (side in listOf("top", "right", "bottom", "left")) m["border-$side"] = value
                "background" -> {
                    val c = MailCss.firstColorToken(value)
                    if (c != null) m["background-color"] = c
                    else if (value.trim().equals("none", true)) m.remove("background-color")
                }
                "text-decoration-line" -> m["text-decoration"] = value
                "font" -> {
                    for (tok in value.split(' ', '\t')) {
                        val t = tok.substringBefore('/').lowercase()
                        when {
                            t == "bold" || t == "bolder" || t.toIntOrNull()?.let { it >= 600 } == true -> m["font-weight"] = "bold"
                            t == "italic" || t == "oblique" -> m["font-style"] = "italic"
                            t.firstOrNull()?.isDigit() == true && t.any { it.isLetter() || it == '%' } -> m["font-size"] = t
                        }
                    }
                    m["font-family"] = value.substringAfterLast(' ')
                }
                else -> m[prop] = value
            }
        }

        private fun edge(value: String?, sizePx: Float): Edge? {
            if (value == null) return null
            var width: Float? = null
            var style: String? = null
            var color: Int? = null
            for (tok in value.split(' ', '\t').filter { it.isNotBlank() }) {
                val t = tok.lowercase()
                when {
                    t in setOf("none", "hidden") -> return null
                    t in setOf("solid", "dashed", "dotted", "double", "groove", "ridge", "inset", "outset") -> style = t
                    t == "thin" -> width = 1f
                    t == "medium" -> width = 2f
                    t == "thick" -> width = 4f
                    else -> {
                        val len = MailCss.parseLength(t, sizePx)
                        if (len != null) width = len else MailCss.parseColor(t)?.let { color = it }
                    }
                }
            }
            val w = width ?: if (style != null) 2f else return null
            if (w <= 0f) return null
            val c = color ?: opts.muted
            if ((c ushr 24) == 0) return null
            return Edge(minOf(w, 8f), c)
        }

        private fun alignOf(v: String?): Int? = when (v?.trim()?.lowercase()) {
            "center", "-webkit-center", "-moz-center", "middle" -> 1
            "right", "end" -> 2
            "left", "start", "justify" -> 0
            else -> null
        }

        private fun fontSize(value: String?, parent: Float): Float? {
            val v = value?.trim()?.lowercase() ?: return null
            val kw = when (v) {
                "xx-small" -> 0.6f; "x-small" -> 0.7f; "small" -> 0.85f; "medium" -> 1f
                "large" -> 1.15f; "x-large" -> 1.4f; "xx-large" -> 1.8f
                "smaller" -> 0.85f; "larger" -> 1.2f
                else -> null
            }
            if (kw != null) return if (v == "smaller" || v == "larger") parent * kw else opts.baseSizePx * kw
            MailCss.parsePercent(v)?.let { return parent * it / 100f }
            return MailCss.parseLength(v, parent)
        }

        private fun computeStyle(el: El, parent: St): Pair<St, Props> {
            val d = declarations(el)
            val p = Props()
            var size = parent.size
            var bold = parent.bold
            var italic = parent.italic
            var underline = parent.underline
            var strike = parent.strike
            var mono = parent.mono
            var pre = parent.pre
            var align = parent.align
            var lineHeight = parent.lineHeight
            var color = parent.color
            var href = parent.href
            var runBg = parent.runBg
            var mt = 0f; var mb = 0f
            val name = el.name
            val a = el.attrs

            // ---- user-agent defaults
            when (name) {
                "b", "strong", "th" -> bold = true
                "i", "em", "cite", "dfn", "var", "address" -> italic = true
                "u", "ins" -> underline = true
                "s", "strike", "del" -> strike = true
                "code", "tt", "kbd", "samp" -> mono = true
                "pre" -> { mono = true; pre = true; mt = 1f; mb = 1f }
                "small" -> size *= 0.85f
                "big" -> size *= 1.2f
                "sub", "sup" -> size *= 0.8f
                "mark" -> runBg = MailCss.blend(0xFFFFF59D.toInt(), parent.bg)
                "center" -> align = 1
                "p" -> { mt = 1f; mb = 1f }
                "h1" -> { size *= 2f; bold = true; mt = 0.67f; mb = 0.67f }
                "h2" -> { size *= 1.5f; bold = true; mt = 0.83f; mb = 0.83f }
                "h3" -> { size *= 1.17f; bold = true; mt = 1f; mb = 1f }
                "h4" -> { bold = true; mt = 1.33f; mb = 1.33f }
                "h5" -> { size *= 0.83f; bold = true; mt = 1.67f; mb = 1.67f }
                "h6" -> { size *= 0.67f; bold = true; mt = 2.33f; mb = 2.33f }
                "ul", "ol", "dl" -> { mt = if (listStack.isEmpty()) 1f else 0f; mb = mt }
                "blockquote" -> { mt = 0.3f; mb = 0.3f }
                "a" -> if (a["href"] != null) {
                    href = a["href"]!!.trim().ifEmpty { null }
                    color = LINK_MARK
                    underline = true
                }
                "font" -> {
                    MailCss.parseColor(a["color"])?.let { if ((it ushr 24) != 0) color = it }
                    a["size"]?.trim()?.let { s ->
                        val n = s.removePrefix("+").removePrefix("-").toIntOrNull()
                        if (n != null) {
                            val rel = if (s.startsWith("+") || s.startsWith("-")) 3 + (if (s.startsWith("-")) -n else n) else n
                            val f = when (rel.coerceIn(1, 7)) { 1 -> 0.63f; 2 -> 0.82f; 3 -> 1f; 4 -> 1.13f; 5 -> 1.5f; 6 -> 2f; else -> 3f }
                            size = opts.baseSizePx * f
                        }
                    }
                    a["face"]?.let { if (isMono(it)) mono = true }
                }
            }
            if (name == "body" || name == "td" || name == "table") {
                MailCss.parseColor(a["text"])?.let { if (name == "body" && (it ushr 24) != 0) color = it }
            }
            alignOf(a["align"])?.let { if (name != "table" && name != "img" && name != "hr") align = it }
            if (name == "table" && alignOf(a["align"]) == 1) p.center = true
            a["valign"]?.lowercase()?.let { p.valign = when (it) { "middle" -> 1; "bottom" -> 2; else -> 0 } }

            // ---- presentational attributes
            if (name != "body" && name != "html") {
                MailCss.parseColor(a["bgcolor"])?.let { if ((it ushr 24) != 0) p.bg = it }
            }
            if (name == "table" || name == "td" || name == "th" || name == "img") {
                a["width"]?.let { w ->
                    MailCss.parsePercent(w)?.let { p.widthPct = it } ?: MailCss.parseLength(w, size)?.let { p.widthPx = it }
                }
            }

            // ---- CSS declarations (override the above)
            d["font-size"]?.let { s -> fontSize(s, parent.size)?.let { size = it.coerceIn(0f, 80f) } }
            d["font-weight"]?.lowercase()?.let { w ->
                bold = w == "bold" || w == "bolder" || (w.toIntOrNull()?.let { it >= 600 } ?: (w != "normal" && w != "lighter" && bold))
            }
            d["font-style"]?.lowercase()?.let { italic = it == "italic" || it == "oblique" }
            d["font-family"]?.let { mono = isMono(it) }
            d["white-space"]?.lowercase()?.let { pre = it.startsWith("pre") || it == "break-spaces" }
            d["text-align"]?.let { v -> alignOf(v)?.let { align = it } }
            d["text-decoration"]?.lowercase()?.let { v ->
                if (v.contains("none")) { underline = false; strike = false }
                if (v.contains("underline")) underline = true
                if (v.contains("line-through")) strike = true
            }
            d["color"]?.let { v ->
                if (v.trim().lowercase() == "inherit") Unit else MailCss.parseColor(v)?.let { c ->
                    if ((c ushr 24) != 0) color = c
                }
            }
            d["line-height"]?.trim()?.lowercase()?.let { v ->
                lineHeight = when {
                    v == "normal" -> null
                    v.toFloatOrNull() != null -> v.toFloat()
                    MailCss.parsePercent(v) != null -> MailCss.parsePercent(v)!! / 100f
                    else -> MailCss.parseLength(v, size)?.let { if (size > 0f) it / size else null }
                }?.coerceIn(0.9f, 3f)
            }

            val em = size
            fun len(prop: String): Float? = MailCss.parseLength(d[prop], em)
            d["background-color"]?.let { v -> MailCss.parseColor(v)?.let { c -> if ((c ushr 24) != 0) p.bg = c else p.bg = 0 } }
            p.padSet = d.keys.any { it.startsWith("padding") }
            len("padding-top")?.let { p.padT = it.coerceAtLeast(0f) }
            len("padding-right")?.let { p.padR = it.coerceAtLeast(0f) }
            len("padding-bottom")?.let { p.padB = it.coerceAtLeast(0f) }
            len("padding-left")?.let { p.padL = it.coerceAtLeast(0f) }
            len("margin-top")?.let { mt = it / em }
            len("margin-bottom")?.let { mb = it / em }
            len("margin-left")?.let { p.marL = it.coerceAtLeast(0f) }
            if (d["margin-left"]?.trim() == "auto" && d["margin-right"]?.trim() == "auto") p.center = true
            d["width"]?.let { w -> MailCss.parsePercent(w)?.let { p.widthPct = it } ?: MailCss.parseLength(w, em)?.let { p.widthPx = it } }
            d["max-width"]?.let { w -> MailCss.parseLength(w, em)?.let { p.maxW = it } }
            p.left = edge(d["border-left"], em) ?: p.left
            p.right = edge(d["border-right"], em) ?: p.right
            p.top = edge(d["border-top"], em) ?: p.top
            p.bottom = edge(d["border-bottom"], em) ?: p.bottom
            p.display = d["display"]?.trim()?.lowercase()

            // ---- defaults that depend on the element
            if (name == "blockquote" && d["border-left"] == null && d["padding-left"] == null) {
                p.left = Edge(2f, opts.muted); p.padL = 10f; p.marL = if (d["margin-left"] == null) 4f else p.marL
            }
            if (name == "ul" || name == "ol" || name == "dd") {
                if (d["padding-left"] == null && d["margin-left"] == null) p.padL = if (name == "dd") 24f else 20f
            }
            if (name == "td" || name == "th") {
                // Real cellpadding is applied by the table builder; here only CSS padding counts.
            }
            // bg of the page itself is the app's surface: never paint the document body over it.
            if (name == "body" || name == "html") p.bg = 0

            p.hidden = a.containsKey("hidden") ||
                p.display == "none" ||
                d["visibility"]?.trim()?.lowercase() == "hidden" ||
                d["mso-hide"]?.trim()?.lowercase() == "all" ||
                d["opacity"]?.trim()?.toFloatOrNull() == 0f ||
                size < 2f && name != "img" && name != "table" && name != "td" ||
                (d["overflow"]?.trim()?.lowercase() == "hidden" &&
                    (len("max-height") == 0f || len("height") == 0f))

            val bg = if (p.bg != 0) MailCss.blend(p.bg, parent.bg) else parent.bg
            if (p.bg != 0) p.bg = bg
            // Inline boxes paint their background behind the text only.
            val inlineBg = p.bg != 0 && name in setOf("span", "a", "font", "b", "i", "u", "strong", "em", "mark", "code")
            val st = St(
                color = color, size = size, bold = bold, italic = italic, underline = underline, strike = strike,
                mono = mono, pre = pre, align = align, lineHeight = lineHeight, href = href,
                bg = if (inlineBg) parent.bg else bg,
                runBg = if (inlineBg) bg else if (name in BLOCK_TAGS) 0 else runBg,
            )
            p.marT = mt * em
            p.marB = mb * em
            return st to p
        }

        private fun isMono(family: String): Boolean {
            val f = family.lowercase()
            return f.contains("mono") || f.contains("courier") || f.contains("consolas") || f.contains("menlo")
        }

        // ---------------------------------------------------------------- inline accumulator

        inner class Sink(val align: Int, val lineHeight: Float?) {
            val blocks = ArrayList<Block>()
            private val runs = ArrayList<Run>()
            private var pendingSpace = false
            private var lineStart = true

            private fun add(text: String, st: St) {
                runs += Run(
                    text = text, bold = st.bold, italic = st.italic, underline = st.underline, strike = st.strike,
                    color = runColor(st), background = st.runBg, sizePx = st.size.coerceIn(8f, 60f), mono = st.mono, href = st.href,
                )
            }

            fun text(s: String, st: St) {
                if (s.isEmpty()) return
                if (st.pre) {
                    add(s, st)
                    lineStart = s.endsWith("\n")
                    pendingSpace = false
                    return
                }
                // Collapse whitespace like a browser: the first space of a run stays in the text node
                // where it occurs (so a space between two links is not underlined as part of the next one).
                val sb = StringBuilder()
                for (ch in s) {
                    if (ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r' || ch == '\u000C') {
                        if (!lineStart && !pendingSpace) { sb.append(' '); pendingSpace = true }
                    } else {
                        sb.append(ch)
                        pendingSpace = false
                        lineStart = false
                    }
                }
                if (sb.isNotEmpty()) add(sb.toString(), st)
            }

            fun br(st: St) {
                add("\n", st)
                lineStart = true
                pendingSpace = false
            }

            fun flush() {
                if (runs.isEmpty()) return
                val list = ArrayList(runs)
                runs.clear()
                lineStart = true
                pendingSpace = false
                val allBreaks = list.all { it.text == "\n" }
                val visible = list.any { it.text.isNotBlank() && it.text != "\n" }
                if (!visible && !allBreaks) return // whitespace-only
                if (allBreaks) {
                    // n <br>s give n blank lines; an empty line needs a character to have height.
                    val last = list.last()
                    val n = list.size
                    val text = "\n".repeat(n - 1) + " "
                    blocks += paraOf(listOf(Run(text, false, false, false, false, last.color, 0, last.sizePx, false, null)))
                    return
                }
                // A single trailing <br> does not add a line.
                val tail = list.last()
                if (tail.text == "\n") list.removeAt(list.size - 1)
                // Trailing spaces never show.
                val end = list.last()
                if (end.text.endsWith(" ") && end.text != "\n") {
                    list[list.size - 1] = Run(end.text.trimEnd(' '), end.bold, end.italic, end.underline, end.strike, end.color, end.background, end.sizePx, end.mono, end.href)
                }
                blocks += paraOf(list)
            }

            private fun paraOf(r: List<Run>): Para {
                val maxSize = r.maxOf { it.sizePx }
                return Para(r, align, maxSize * (lineHeight ?: 1.4f))
            }
        }

        // ---------------------------------------------------------------- walking

        fun run(root: El): Doc {
            val st = St(
                color = null, size = opts.baseSizePx, bold = false, italic = false, underline = false, strike = false,
                mono = false, pre = false, align = 0, lineHeight = null, href = null, bg = opts.surface, runBg = 0,
            )
            val sink = Sink(0, null)
            walkChildren(root, st, sink)
            sink.flush()
            return Doc(collapse(sink.blocks), hasRemote)
        }

        private fun walkChildren(el: El, st: St, sink: Sink) {
            if (depth > 100) return
            depth++
            for (k in el.kids) {
                when (k) {
                    is String -> sink.text(k, st)
                    is El -> element(k, st, sink)
                }
            }
            depth--
        }

        /** Max-of-neighbours margin collapsing, so p/p or h1/p do not double their gaps. */
        private fun collapse(list: List<Block>): List<Block> {
            for (i in 0 until list.size - 1) {
                val gap = maxOf(list[i].spaceAfter, list[i + 1].spaceBefore)
                list[i].spaceAfter = gap
                list[i + 1].spaceBefore = 0f
            }
            return list
        }

        private fun element(el: El, parent: St, sink: Sink) {
            val name = el.name
            if (name == "head") return
            val (st, p) = computeStyle(el, parent)
            if (p.hidden) return

            when (name) {
                "br" -> { sink.br(st); return }
                "hr" -> {
                    sink.flush()
                    val r = Rule(p.top?.color ?: p.bottom?.color ?: opts.muted)
                    r.spaceBefore = 8f; r.spaceAfter = 8f
                    sink.blocks += r
                    return
                }
                "img" -> { sink.flush(); image(el, st, p)?.let { sink.blocks += it }; return }
                "table" -> { sink.flush(); sink.blocks += table(el, st, p); return }
            }

            val buttonLike = name != "li" && name !in BLOCK_TAGS &&
                (p.display == "inline-block" || p.display == "block" || p.display == "flex") &&
                (p.bg != 0 || p.left != null || p.top != null || p.padL > 0f || p.padT > 0f || name == "a")
            val isBlock = name in BLOCK_TAGS || p.display == "block" || p.display == "list-item" || p.display == "flex" ||
                p.display == "grid" || buttonLike

            if (!isBlock) {
                walkChildren(el, st, sink)
                return
            }

            sink.flush()
            val inner = Sink(st.align, st.lineHeight)
            if (name == "ul" || name == "ol") listStack += intArrayOf(if (name == "ol") 1 else 0, 0)
            if (name == "li") {
                val top = listStack.lastOrNull()
                val bullet = if (top == null) "\u2022 " else if (top[0] == 1) { top[1]++; "${top[1]}. " } else "\u2022 "
                inner.text(bullet, st.copy(color = null, bold = false, underline = false, href = null))
            }
            walkChildren(el, st, inner)
            inner.flush()
            if (name == "ul" || name == "ol") listStack.removeAt(listStack.size - 1)

            val children = collapse(inner.blocks)
            val fit = buttonLike && p.widthPct == null && p.widthPx == null
            val box = makeBox(children, null, p, fit = fit, fitAlign = parent.align, center = p.center || (parent.align == 1 && p.maxW != null))
            if (box == null) {
                if (children.isNotEmpty()) {
                    children.first().spaceBefore = maxOf(children.first().spaceBefore, p.marT)
                    children.last().spaceAfter = maxOf(children.last().spaceAfter, p.marB)
                    sink.blocks += children
                }
            } else {
                box.spaceBefore = p.marT
                box.spaceAfter = p.marB
                sink.blocks += box
            }
        }

        /** Returns null when the box would have no visual effect, so callers can flatten it. */
        private fun makeBox(
            children: List<Block>, rows: List<TRow>?, p: Props,
            fit: Boolean = false, fitAlign: Int = 0, center: Boolean = p.center, force: Boolean = false,
        ): Box? {
            val maxW = p.maxW ?: p.widthPx
            if (!force && !fit && rows == null && !p.hasVisual && maxW == null) return null
            if (!force && children.isEmpty() && rows == null && p.bg == 0 && p.border == null && p.padT + p.padB == 0f) return null
            return Box(
                children = children, rows = rows, background = p.bg,
                padLeft = p.padL, padTop = p.padT, padRight = p.padR, padBottom = p.padB, marginLeft = p.marL,
                border = p.border, maxWidthPx = maxW, widthPct = p.widthPct, center = center, fit = fit, fitAlign = fitAlign,
            )
        }

        // ---------------------------------------------------------------- images

        private fun image(el: El, st: St, p: Props): Img? {
            val src = el.attrs["src"]?.trim() ?: return null
            if (src.isEmpty()) return null
            val lower = src.lowercase()
            val remote = lower.startsWith("http:") || lower.startsWith("https:") || lower.startsWith("//")
            if (remote) hasRemote = true
            val h = el.attrs["height"]?.let { MailCss.parseLength(it, st.size) }
            return Img(
                src = src,
                widthPx = p.widthPx,
                heightPx = h,
                widthPct = p.widthPct,
                alt = el.attrs["alt"]?.trim().orEmpty(),
                href = st.href,
                align = if (alignOf(el.attrs["align"]) != null) alignOf(el.attrs["align"])!! else st.align,
            )
        }

        // ---------------------------------------------------------------- tables

        private fun collectRows(el: El, out: MutableList<El>) {
            for (k in el.kids) {
                if (k !is El) continue
                when (k.name) {
                    "tr" -> out += k
                    "thead", "tbody", "tfoot" -> collectRows(k, out)
                }
            }
        }

        private fun table(el: El, st: St, p: Props): List<Block> {
            val trs = ArrayList<El>()
            collectRows(el, trs)
            if (trs.isEmpty()) return emptyList()
            // Browsers default to 1px; dropping it keeps trivially nested layout tables flat.
            val cellPadding = el.attrs["cellpadding"]?.let { MailCss.parseLength(it, st.size) } ?: 0f
            val borderAttr = el.attrs["border"]?.toFloatOrNull() ?: 0f
            val tableSt = st

            val rows = ArrayList<TRow>()
            for (tr in trs) {
                val (trSt, trP) = computeStyle(tr, tableSt)
                if (trP.hidden) continue
                val cells = ArrayList<TCell>()
                val widths = ArrayList<Pair<Float?, Float?>>() // (px, pct)
                val imageOnly = ArrayList<Boolean>()
                for (c in tr.kids) {
                    if (c !is El || (c.name != "td" && c.name != "th")) continue
                    val (cSt0, cP) = computeStyle(c, trSt)
                    if (cP.hidden) continue
                    val cSt = if (trP.bg != 0 && cP.bg == 0) cSt0.copy(bg = trP.bg) else cSt0
                    if (!cP.padSet) {
                        cP.padL = cellPadding; cP.padR = cellPadding; cP.padT = cellPadding; cP.padB = cellPadding
                    }
                    if (cP.bg == 0 && trP.bg != 0) cP.bg = trP.bg
                    if (borderAttr > 0f && cP.left == null) {
                        val e = Edge(1f, opts.muted)
                        cP.left = e; cP.right = e; cP.top = e; cP.bottom = e
                    }
                    val inner = Sink(cSt.align, cSt.lineHeight)
                    walkChildren(c, cSt, inner)
                    inner.flush()
                    val box = makeBox(collapse(inner.blocks), null, cP, force = true, center = false)!!
                    widths += cP.widthPx to cP.widthPct
                    imageOnly += inner.blocks.isNotEmpty() && inner.blocks.all { it is Img }
                    cells += TCell(box, 1f, cP.valign)
                }
                if (cells.isEmpty()) continue
                val horizontal = cells.size > 1 &&
                    cells.sumOf { minWidth(it.box).toDouble() }.toFloat() <= opts.availableWidthPx
                val weighted = if (horizontal) applyWeights(cells, widths, imageOnly) else cells
                rows += TRow(weighted, horizontal)
            }
            if (rows.isEmpty()) return emptyList()

            val widthIsFull = p.widthPct == null || p.widthPct == 100f
            val fullyPlain = p.bg == 0 && p.border == null && p.padL + p.padR + p.padT + p.padB == 0f && p.marL == 0f &&
                p.maxW == null && p.widthPx == null && widthIsFull
            val center = p.center || (st.align == 1 && (p.widthPx != null || p.widthPct != null) && p.widthPct != 100f)
            // The overwhelmingly common wrapper: one row, one cell.
            if (rows.size == 1 && rows[0].cells.size == 1) {
                val only = rows[0].cells[0].box
                if (fullyPlain && !center) {
                    val plainCell = only.background == 0 && only.border == null && only.padLeft + only.padRight + only.padTop + only.padBottom == 0f &&
                        only.marginLeft == 0f && only.maxWidthPx == null && only.widthPct == null && !only.center && only.rows == null
                    if (plainCell) {
                        val kids = only.children
                        if (kids.isNotEmpty()) {
                            kids.first().spaceBefore = maxOf(kids.first().spaceBefore, p.marT)
                            kids.last().spaceAfter = maxOf(kids.last().spaceAfter, p.marB)
                        }
                        return kids
                    }
                    only.spaceBefore = p.marT; only.spaceAfter = p.marB
                    return listOf(only)
                }
                val wrapper = makeBox(listOf(only), null, p, force = true, center = center)!!
                wrapper.spaceBefore = p.marT; wrapper.spaceAfter = p.marB
                return listOf(wrapper)
            }
            val box = makeBox(emptyList(), rows, p, force = true, center = center)!!
            box.spaceBefore = p.marT; box.spaceAfter = p.marB
            return listOf(box)
        }

        private fun applyWeights(cells: List<TCell>, widths: List<Pair<Float?, Float?>>, imageOnly: List<Boolean>): List<TCell> {
            val px = widths.map { it.first }
            val pct = widths.map { it.second }
            val weights = FloatArray(cells.size) { 1f }
            when {
                px.all { it != null } -> for (i in cells.indices) weights[i] = px[i]!!
                pct.all { it != null } -> for (i in cells.indices) weights[i] = pct[i]!!
                else -> {
                    val known = cells.indices.filter { px[it] != null || pct[it] != null }
                    val usePct = known.any { pct[it] != null }
                    for (i in known) weights[i] = (if (usePct) pct[i] else px[i]) ?: 1f
                    val unknown = cells.indices.filter { it !in known }
                    if (unknown.isNotEmpty()) {
                        val fill = if (known.isEmpty()) 1f else if (usePct) maxOf(5f, (100f - known.sumOf { weights[it].toDouble() }.toFloat()) / unknown.size)
                        else known.sumOf { weights[it].toDouble() }.toFloat() / known.size
                        for (i in unknown) weights[i] = fill
                    }
                    // Small images with no declared width shrink-wrap instead of taking an equal share.
                    for (i in unknown) if (imageOnly[i]) weights[i] = 0f
                }
            }
            return cells.mapIndexed { i, c -> TCell(c.box, if (weights[i] <= 0f) 0f else maxOf(weights[i], 0.5f), c.valign) }
        }
    }
}
