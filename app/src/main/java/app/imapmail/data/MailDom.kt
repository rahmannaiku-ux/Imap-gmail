package app.imapmail.data

/** One element of the parsed email document. Children are either [El] or [String] (decoded text). */
internal class El(val name: String, val attrs: Map<String, String>) {
    var parent: El? = null
    val kids = ArrayList<Any>()
    val classes: Set<String> =
        attrs["class"]?.split(' ', '\t', '\n', '\r')?.filter { it.isNotEmpty() }?.map { it.lowercase() }?.toSet()
            ?: emptySet()
    val id: String? get() = attrs["id"]
}

internal class DomResult(val root: El, val styleSheets: List<String>)

/**
 * A small, forgiving HTML tree builder. It is not a full HTML5 parser; it handles what email needs:
 * void elements, optional end tags (p, li, td, tr...), stray end tags, and absurd nesting.
 * Scripts, frames, svg, noscript and similar content are dropped; <style> text is collected.
 */
internal object MailDom {
    private const val MAX_DEPTH = 120
    private const val MAX_ELEMENTS = 60_000

    private val VOID = setOf("area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "param", "source", "track", "wbr")

    /** Elements whose entire content is discarded. */
    private val SKIP = setOf("script", "iframe", "noembed", "noframes", "title", "textarea", "svg", "math", "noscript", "template", "object", "applet", "select", "canvas", "audio", "video")

    private val BLOCK_STARTS = setOf(
        "address", "article", "aside", "blockquote", "center", "dd", "details", "div", "dl", "dt", "fieldset", "figure",
        "footer", "form", "h1", "h2", "h3", "h4", "h5", "h6", "header", "hr", "li", "main", "nav", "ol", "p", "pre",
        "section", "table", "ul",
    )

    /** Names that stop an end tag from closing elements that sit outside them. */
    private val SCOPE_BARRIER = setOf("td", "th", "table", "caption")

    fun parse(html: String): DomResult {
        val root = El("#root", emptyMap())
        val stack = ArrayList<El>()
        stack += root
        val sheets = ArrayList<String>()
        var skipName: String? = null
        var skipDepth = 0
        var inStyle = false
        var elements = 0

        fun top() = stack.last()
        fun popTo(index: Int) {
            while (stack.size > index) stack.removeAt(stack.size - 1)
        }
        fun indexOfOpen(name: String, stopAtBarrier: Boolean): Int {
            for (i in stack.size - 1 downTo 1) {
                val n = stack[i].name
                if (n == name) return i
                if (stopAtBarrier && n in SCOPE_BARRIER && name !in SCOPE_BARRIER) return -1
            }
            return -1
        }

        for (t in MailHtml.tokenize(html)) {
            if (skipName != null) {
                if (t is MailHtml.Tok.Tag && t.name == skipName && !t.selfClose) {
                    if (t.isEnd) { skipDepth--; if (skipDepth == 0) skipName = null } else skipDepth++
                }
                continue
            }
            when (t) {
                is MailHtml.Tok.Doctype, is MailHtml.Tok.Comment -> Unit
                is MailHtml.Tok.Text -> {
                    if (inStyle) {
                        sheets += t.s
                    } else {
                        val s = MailHtml.decodeEntities(t.s)
                        if (s.isNotEmpty()) top().kids += s
                    }
                }
                is MailHtml.Tok.Tag -> {
                    val name = t.name
                    if (t.isEnd) {
                        if (name == "style") { inStyle = false; continue }
                        if (name == "br") { // "</br>" is treated as "<br>" by browsers
                            val e = El("br", emptyMap()); e.parent = top(); top().kids += e
                            continue
                        }
                        val i = indexOfOpen(name, stopAtBarrier = true)
                        if (i > 0) popTo(i)
                        continue
                    }
                    if (name == "style") { inStyle = true; continue }
                    if (name in SKIP) {
                        if (!t.selfClose) { skipName = name; skipDepth = 1 }
                        continue
                    }
                    if (++elements > MAX_ELEMENTS) continue

                    // Implied end tags.
                    when (name) {
                        "li" -> {
                            val li = indexOfOpen("li", stopAtBarrier = true)
                            val list = maxOf(indexOfOpen("ul", true), indexOfOpen("ol", true))
                            if (li > 0 && li > list) popTo(li)
                        }
                        "td", "th" -> {
                            val c = maxOf(indexOfOpen("td", false), indexOfOpen("th", false))
                            val tr = indexOfOpen("tr", false)
                            if (c > 0 && c > tr) popTo(c)
                        }
                        "tr" -> {
                            val tr = indexOfOpen("tr", false)
                            val table = indexOfOpen("table", false)
                            if (tr > 0 && tr > table) popTo(tr)
                        }
                        "tbody", "thead", "tfoot" -> {
                            val sec = maxOf(indexOfOpen("tbody", false), indexOfOpen("thead", false), indexOfOpen("tfoot", false))
                            val table = indexOfOpen("table", false)
                            if (sec > 0 && sec > table) popTo(sec)
                        }
                    }
                    if (name in BLOCK_STARTS && top().name == "p") stack.removeAt(stack.size - 1)

                    val attrs = LinkedHashMap<String, String>()
                    for (a in t.attrs) if (a.name !in attrs) attrs[a.name] = MailHtml.decodeEntities(a.value ?: "")
                    val el = El(name, attrs)
                    el.parent = top()
                    top().kids += el
                    if (name !in VOID && !t.selfClose && stack.size < MAX_DEPTH) stack += el
                }
            }
        }
        return DomResult(root, sheets)
    }
}
