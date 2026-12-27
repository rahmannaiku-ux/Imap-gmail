package app.imapmail.data

/**
 * Email HTML utilities. Pure Kotlin (no Android classes) so it can be unit-tested on a plain JVM.
 *
 * Messages are DISPLAYED by the native pipeline (MailDom -> MailCss -> MailLayout -> MailBodyView);
 * no web view is involved. This object provides what that pipeline and the MIME layer share: the
 * tolerant tokenizer, entity decoding, cid helpers, plain-text <-> HTML conversion and document
 * merging.
 *
 * [render] (with [Options], [Lookup], [HeaderInfo]) is a separate sanitising HTML generator that is NOT
 * used for display any more. It is kept, with its tests, for exporting or printing a message as safe
 * HTML. It can be deleted without affecting the app.
 */
object MailHtml {

    /** Host used for locally served inline (cid) images. Never resolves on the real network. */
    const val CID_HOST = "cid.imapmail.invalid"

    const val TRANSPARENT_PIXEL =
        "data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7"

    /** Local URL for the inline resource at [index] (used only by [render]). */
    fun cidUrl(index: Int): String = "https://$CID_HOST/r/$index"

    /** Maps references found in the HTML to URLs. Values are ready-to-use URLs. */
    class Lookup(
        val byCid: Map<String, String> = emptyMap(),
        val byLocation: Map<String, String> = emptyMap(),
    )

    /** Link schemes the app's own header uses; the sanitiser never lets email content produce them. */
    const val ATTACHMENT_SCHEME = "imapmail-att"
    const val ACTION_SCHEME = "imapmail-act"
    const val ACTION_LOAD_IMAGES = "images"

    /** What the in-document message header shows (Gmail-style: it scrolls with the message). */
    class HeaderInfo(
        val subject: String,
        val fromName: String,
        val fromAddress: String,
        val date: String,
        val to: List<String> = emptyList(),
        val cc: List<String> = emptyList(),
        val bcc: List<String> = emptyList(),
        /** Downloadable attachments as (index, name). */
        val attachments: List<Pair<Int, String>> = emptyList(),
    )

    class Options(
        val header: HeaderInfo? = null,
        val allowRemote: Boolean = false,
        val dark: Boolean = false,
        /** CSS colours used only when [dark] is true and the email defines no colours of its own. */
        val darkBackground: String = "#1f1f1f",
        val darkForeground: String = "#e3e3e3",
    )

    class Rendered(
        /** A complete HTML document, ready for loadDataWithBaseURL. */
        val html: String,
        /** True when the email references remote images/styles (whether or not they were allowed). */
        val hasRemote: Boolean,
        /** True when the dark defaults were applied (the email defines no colours of its own). */
        val darkApplied: Boolean,
    )

    // ================================================================== tokenizer

    internal class Attr(val name: String, val value: String?)

    internal sealed class Tok {
        class Text(val s: String) : Tok()
        class Comment : Tok()
        class Doctype(val raw: String) : Tok()
        class Tag(
            val name: String,
            val isEnd: Boolean,
            val selfClose: Boolean,
            val attrs: List<Attr>,
            val raw: String,
        ) : Tok()
    }

    private val RAW_TEXT = setOf("script", "style", "textarea", "title", "xmp", "iframe", "noembed", "noframes")

    internal fun tokenize(src: String): List<Tok> {
        val out = ArrayList<Tok>()
        val n = src.length
        var i = 0
        val text = StringBuilder()
        fun flush() {
            if (text.isNotEmpty()) {
                out += Tok.Text(text.toString())
                text.setLength(0)
            }
        }
        while (i < n) {
            if (src[i] != '<') {
                val j = src.indexOf('<', i).let { if (it < 0) n else it }
                text.append(src, i, j)
                i = j
                continue
            }
            val next = if (i + 1 < n) src[i + 1] else ' '
            when {
                src.startsWith("<!-->", i) -> { flush(); out += Tok.Comment(); i += 5 }
                src.startsWith("<!--->", i) -> { flush(); out += Tok.Comment(); i += 6 }
                src.startsWith("<!--", i) -> {
                    val end = src.indexOf("-->", i + 4)
                    flush(); out += Tok.Comment()
                    i = if (end < 0) n else end + 3
                }
                next == '!' || next == '?' -> {
                    val end = src.indexOf('>', i + 2)
                    val stop = if (end < 0) n else end + 1
                    val raw = src.substring(i, stop)
                    flush()
                    out += if (next == '!' && raw.length >= 9 && raw.regionMatches(2, "doctype", 0, 7, ignoreCase = true)) {
                        Tok.Doctype(raw)
                    } else {
                        Tok.Comment()
                    }
                    i = stop
                }
                next == '/' && i + 2 < n && src[i + 2].isLetter() -> {
                    var p = i + 2
                    while (p < n && !src[p].isWhitespace() && src[p] != '>' && src[p] != '/') p++
                    val name = src.substring(i + 2, p).lowercase()
                    val end = src.indexOf('>', p)
                    val stop = if (end < 0) n else end + 1
                    flush()
                    out += Tok.Tag(name, true, false, emptyList(), src.substring(i, stop))
                    i = stop
                }
                next.isLetter() -> {
                    flush()
                    i = parseStartTag(src, i, out)
                }
                else -> { text.append('<'); i++ }
            }
        }
        flush()
        return out
    }

    /** Parses one start tag at [start]; appends it (and raw-text content, if any); returns the new index. */
    private fun parseStartTag(src: String, start: Int, out: MutableList<Tok>): Int {
        val n = src.length
        var p = start + 1
        while (p < n && !src[p].isWhitespace() && src[p] != '/' && src[p] != '>') p++
        val name = src.substring(start + 1, p).lowercase()
        val attrs = ArrayList<Attr>()
        var selfClose = false
        while (p < n) {
            while (p < n && src[p].isWhitespace()) p++
            if (p >= n) break
            val c = src[p]
            if (c == '>') { p++; break }
            if (c == '/') {
                if (p + 1 < n && src[p + 1] == '>') { selfClose = true; p += 2; break }
                p++
                continue
            }
            val an = p
            p++ // the first character always belongs to the name (even a stray '=')
            while (p < n && !src[p].isWhitespace() && src[p] != '=' && src[p] != '>' && src[p] != '/') p++
            val aname = src.substring(an, p).lowercase()
            while (p < n && src[p].isWhitespace()) p++
            var value: String? = null
            if (p < n && src[p] == '=') {
                p++
                while (p < n && src[p].isWhitespace()) p++
                if (p < n && (src[p] == '"' || src[p] == '\'')) {
                    val q = src[p]
                    val e = src.indexOf(q, p + 1)
                    value = src.substring(p + 1, if (e < 0) n else e)
                    p = if (e < 0) n else e + 1
                } else {
                    val vs = p
                    while (p < n && !src[p].isWhitespace() && src[p] != '>') p++
                    value = src.substring(vs, p)
                }
            }
            attrs += Attr(aname, value)
        }
        out += Tok.Tag(name, false, selfClose, attrs, src.substring(start, p))
        if (name in RAW_TEXT && !selfClose) {
            val close = "</$name"
            var k = p
            while (true) {
                val idx = src.indexOf(close, k, ignoreCase = true)
                if (idx < 0) {
                    if (p < n) out += Tok.Text(src.substring(p))
                    return n
                }
                val after = idx + close.length
                if (after >= n || src[after].isWhitespace() || src[after] == '>' || src[after] == '/') {
                    if (idx > p) out += Tok.Text(src.substring(p, idx))
                    return idx
                }
                k = after
            }
        }
        return p
    }

    // ================================================================== entities

    private val NAMED = mapOf(
        "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to "\u00A0",
        "copy" to "\u00A9", "reg" to "\u00AE", "trade" to "\u2122", "hellip" to "\u2026",
        "ndash" to "\u2013", "mdash" to "\u2014", "lsquo" to "\u2018", "rsquo" to "\u2019",
        "ldquo" to "\u201C", "rdquo" to "\u201D", "bull" to "\u2022", "middot" to "\u00B7",
        "euro" to "\u20AC", "pound" to "\u00A3", "yen" to "\u00A5", "cent" to "\u00A2",
        "laquo" to "\u00AB", "raquo" to "\u00BB", "times" to "\u00D7", "deg" to "\u00B0",
        "zwnj" to "\u200C", "zwj" to "\u200D", "shy" to "\u00AD", "ensp" to "\u2002", "emsp" to "\u2003",
        "thinsp" to "\u2009", "rarr" to "\u2192", "larr" to "\u2190", "check" to "\u2713",
    )

    private val ENTITY_RE = Regex("&(?:#([0-9]{1,7})|#[xX]([0-9a-fA-F]{1,6})|([A-Za-z][A-Za-z0-9]{1,10}));")

    internal fun decodeEntities(s: String): String {
        if (s.indexOf('&') < 0) return s
        return ENTITY_RE.replace(s) { m ->
            val dec = m.groupValues[1]
            val hex = m.groupValues[2]
            val name = m.groupValues[3]
            when {
                dec.isNotEmpty() -> codePoint(dec.toInt(), m.value)
                hex.isNotEmpty() -> codePoint(hex.toInt(16), m.value)
                else -> NAMED[name] ?: NAMED[name.lowercase()] ?: m.value
            }
        }
    }

    private fun codePoint(cp: Int, fallback: String): String =
        if (cp in 1..0x10FFFF && cp !in 0xD800..0xDFFF) String(Character.toChars(cp)) else fallback

    internal fun escapeHtml(s: String): String {
        val sb = StringBuilder(s.length + 16)
        for (c in s) {
            when (c) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    // ================================================================== cid helpers

    /** Normalises a Content-ID or a `cid:` reference so both sides compare equal. */
    fun normCid(raw: String): String {
        var s = raw.trim()
        if (s.regionMatches(0, "cid:", 0, 4, ignoreCase = true)) s = s.substring(4)
        s = s.trim().removePrefix("<").removeSuffix(">").trim()
        if (s.indexOf('%') >= 0) {
            s = try {
                java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")
            } catch (e: Exception) {
                s
            }
        }
        return s.removePrefix("<").removeSuffix(">").lowercase()
    }

    private val CID_REF = Regex("""cid:([^\s"'<>)\\]+)""", RegexOption.IGNORE_CASE)

    /** Every cid the HTML refers to (src, background, url(...)), normalised. */
    fun referencedCids(html: String): Set<String> {
        if (!html.contains("cid:", ignoreCase = true)) return emptySet()
        return CID_REF.findAll(html).map { normCid(it.groupValues[1]) }.filter { it.isNotEmpty() }.toSet()
    }

    // ================================================================== rendering

    private val DROP_TAG_ONLY = setOf(
        "form", "base", "meta", "object", "embed", "applet", "param", "source", "track",
        "portal", "frame", "frameset", "bgsound",
    )

    /** Elements whose whole content is dropped. */
    private val DROP_WITH_CONTENT = setOf("script", "iframe", "noembed", "noframes", "title")

    private val DROP_ATTRS = setOf(
        "srcdoc", "srcset", "sizes", "ping", "target", "download", "autoplay", "formaction",
        "action", "http-equiv", "contenteditable", "cite", "longdesc", "data", "codebase",
        "usemap", "ismap", "manifest", "integrity", "nonce", "is", "autofocus",
    )

    private val URL_ATTRS = setOf("href", "src", "background", "poster", "xlink:href")
    private val COLOR_ATTRS = setOf("bgcolor", "color", "background", "text", "link", "vlink", "alink")

    private val COLOR_CSS = Regex("""(?<![\w-])(?:color|background(?:-color|-image)?)\s*:""", RegexOption.IGNORE_CASE)
    private val URL_FN = Regex("""url\(\s*(?:"([^"]*)"|'([^']*)'|([^)\s]*))\s*\)""", RegexOption.IGNORE_CASE)
    private val IMPORT_RULE = Regex("""@import\b[^;{}]*;?""", RegexOption.IGNORE_CASE)

    private class Ctx(val lookup: Lookup, val opts: Options) {
        var hasRemote = false
        var styled = false
    }

    private fun cleanUrl(s: String): String =
        s.filter { it.code > 0x20 || it == ' ' }.trim()

    private fun isRemote(lower: String) =
        lower.startsWith("http:") || lower.startsWith("https:") || lower.startsWith("//")

    private fun upgrade(url: String): String = when {
        url.startsWith("//") -> "https:$url"
        url.startsWith("http:", ignoreCase = true) -> "https:" + url.substring(5)
        else -> url
    }

    /**
     * Rewrites one URL-bearing attribute. Returns the new value, or null when the attribute must go.
     * For `src` a blocked/missing image becomes a transparent pixel, so no broken-image icon shows.
     */
    private fun rewriteUrl(tag: String, attr: String, raw: String, ctx: Ctx): String? {
        val v = cleanUrl(decodeEntities(raw))
        val lower = v.lowercase()
        val nav = attr == "href" && (tag == "a" || tag == "area")
        val fallback: String? = if (attr == "src") TRANSPARENT_PIXEL else null
        return when {
            lower.startsWith("cid:") ->
                if (nav) null else ctx.lookup.byCid[normCid(v)] ?: fallback
            isRemote(lower) -> when {
                nav -> if (v.startsWith("//")) "https:$v" else v
                else -> {
                    ctx.hasRemote = true
                    if (ctx.opts.allowRemote) upgrade(v) else fallback
                }
            }
            lower.startsWith("mailto:") || lower.startsWith("tel:") || lower.startsWith("sms:") ->
                if (nav) v else null
            lower.startsWith("#") -> if (nav) v else null
            lower.startsWith("data:image/") -> if (nav) null else v
            else -> {
                // Relative reference: only meaningful when a MIME part declared that Content-Location.
                if (nav) null else ctx.lookup.byLocation[v.lowercase()] ?: fallback
            }
        }
    }

    private fun cssUrl(u: String, ctx: Ctx): String {
        val v = cleanUrl(u)
        val lower = v.lowercase()
        return when {
            lower.startsWith("data:image/") || lower.startsWith("data:font/") ||
                lower.startsWith("data:application/font") -> v
            lower.startsWith("cid:") -> ctx.lookup.byCid[normCid(v)] ?: TRANSPARENT_PIXEL
            isRemote(lower) -> {
                ctx.hasRemote = true
                if (ctx.opts.allowRemote) upgrade(v) else TRANSPARENT_PIXEL
            }
            else -> ctx.lookup.byLocation[lower] ?: TRANSPARENT_PIXEL
        }
    }

    private fun sanitizeCss(css: String, ctx: Ctx): String {
        if (COLOR_CSS.containsMatchIn(css)) ctx.styled = true
        var s = css
        if (s.contains("@import", ignoreCase = true)) {
            s = IMPORT_RULE.replace(s) { m ->
                if (m.value.contains("http", ignoreCase = true) || m.value.contains("//")) ctx.hasRemote = true
                ""
            }
        }
        if (s.contains("url(", ignoreCase = true)) {
            s = URL_FN.replace(s) { m ->
                val u = m.groupValues[1].ifEmpty { m.groupValues[2] }.ifEmpty { m.groupValues[3] }
                "url(\"" + cssUrl(u, ctx).replace("\"", "%22").replace("\\", "%5C") + "\")"
            }
        }
        return s
    }

    private fun appendAttr(sb: StringBuilder, name: String, value: String?) {
        sb.append(' ').append(name)
        if (value != null) sb.append("=\"").append(value.replace("\"", "&quot;")).append('"')
    }

    private fun renderTag(t: Tok.Tag, ctx: Ctx, sb: StringBuilder) {
        sb.append('<').append(t.name)
        val seen = HashSet<String>()
        for (a in t.attrs) {
            val n = a.name
            if (!seen.add(n)) continue
            if (n.startsWith("on") || n in DROP_ATTRS) continue
            val v = a.value
            when {
                n == "style" && v != null -> {
                    if (COLOR_CSS.containsMatchIn(v)) ctx.styled = true
                    if (v.contains("url", ignoreCase = true) || v.contains("@import", ignoreCase = true)) {
                        val cleaned = sanitizeCss(decodeEntities(v), ctx)
                        // Re-escape: the value was decoded, and must stay valid inside "..." quotes.
                        sb.append(" style=\"").append(cleaned.replace("&", "&amp;").replace("\"", "&quot;")).append('"')
                    } else {
                        appendAttr(sb, n, v)
                    }
                }
                n in URL_ATTRS -> {
                    if (v != null) {
                        val r = rewriteUrl(t.name, n, v, ctx)
                        if (r != null) {
                            if (n == "background") ctx.styled = true
                            appendAttr(sb, n, r.replace("&", "&amp;"))
                        }
                    }
                }
                else -> {
                    if (n in COLOR_ATTRS) ctx.styled = true
                    appendAttr(sb, n, v)
                }
            }
        }
        sb.append(if (t.selfClose) " />" else ">")
    }

    private fun renderLink(t: Tok.Tag, ctx: Ctx, sb: StringBuilder) {
        val rel = t.attrs.firstOrNull { it.name == "rel" }?.value?.lowercase().orEmpty()
        val href = t.attrs.firstOrNull { it.name == "href" }?.value ?: return
        if (!rel.contains("stylesheet")) return
        val url = cleanUrl(decodeEntities(href))
        if (!isRemote(url.lowercase())) return
        ctx.hasRemote = true
        if (!ctx.opts.allowRemote) return
        ctx.styled = true
        sb.append("<link rel=\"stylesheet\" href=\"").append(escapeHtml(upgrade(url))).append('"')
        t.attrs.firstOrNull { it.name == "media" }?.value?.let { sb.append(" media=\"").append(escapeHtml(decodeEntities(it))).append('"') }
        sb.append('>')
    }

    private const val FONT_STACK =
        "Roboto,\"Helvetica Neue\",Arial,\"Noto Sans\",\"Noto Sans Bengali\",sans-serif"

    /**
     * Defaults only. Everything sits inside :where(), which has zero specificity, so any rule or
     * inline style from the email overrides it regardless of source order.
     * No background is set on html/body in light mode: the WebView's own background provides the
     * canvas, so a sender's `html{background:..}` / `body{background:..}` behave as designed.
     */
    private fun defaultCss(opts: Options, darkApplied: Boolean): String = buildString {
        append(":where(html){-webkit-text-size-adjust:100%;text-size-adjust:100%}")
        append(":where(body){margin:0;padding:8px;font-family:").append(FONT_STACK)
        append(";font-size:15px;line-height:1.45;overflow-wrap:break-word;word-wrap:break-word}")
        append(":where(img){max-width:100%}")
        append(":where(pre){white-space:pre-wrap;word-wrap:break-word}")
        append(":where(blockquote:not([style])){margin:0 0 0 .8ex;padding-left:1ex;border-left:1px solid ")
        append(if (darkApplied) "#5f6368" else "#ccc").append("}")
        if (darkApplied) {
            append("html,body{background:").append(opts.darkBackground).append(";color:").append(opts.darkForeground).append("}")
            append("a{color:#8ab4f8}")
        }
    }

    private fun headerCss(opts: Options, dark: Boolean): String {
        val fg = if (dark) opts.darkForeground else "#202124"
        val sub = if (dark) "#9aa0a6" else "#5f6368"
        val line = if (dark) "#3c4043" else "#e0e0e0"
        val chip = if (dark) "#303134" else "#f1f3f4"
        return ".imh{font-family:$FONT_STACK;color:$fg;padding:12px 16px 10px;margin:0 0 8px;border-bottom:1px solid $line;" +
            "font-size:14px;line-height:1.4;text-align:start;-webkit-text-size-adjust:100%}" +
            ".imh .imh-subj{font-size:20px;line-height:1.3;font-weight:400;margin:0 0 8px;color:$fg}" +
            ".imh .imh-from{font-size:15px;font-weight:600;color:$fg}" +
            ".imh .imh-date{font-size:12px;color:$sub;white-space:nowrap}" +
            ".imh details{font-size:13px;color:$sub;margin-top:2px}" +
            ".imh summary{list-style:none;cursor:pointer;color:$sub}" +
            ".imh summary::-webkit-details-marker{display:none}" +
            ".imh .imh-d div{margin-top:3px;word-break:break-all;color:$sub}" +
            ".imh .imh-chips{margin-top:10px}" +
            ".imh a.imh-chip{display:inline-block;margin:0 6px 6px 0;padding:6px 12px;border:1px solid $line;" +
            "border-radius:16px;background:$chip;color:$fg;font-size:13px;text-decoration:none}"
    }

    private fun headerHtml(h: HeaderInfo, offerImages: Boolean): String = buildString {
        fun e(s: String) = escapeHtml(s)
        append("<div class=\"imh\"><div class=\"imh-subj\" dir=\"auto\">").append(e(h.subject)).append("</div>")
        append("<div><span class=\"imh-from\" dir=\"auto\">").append(e(h.fromName)).append("</span> ")
        append("<span class=\"imh-date\">").append(e(h.date)).append("</span></div>")
        val recipients = h.to + h.cc
        val summary = if (recipients.isEmpty()) "details" else
            "to " + e(recipients.first()) + if (recipients.size > 1) " +${recipients.size - 1}" else ""
        append("<details><summary>").append(summary).append(" &#9662;</summary><div class=\"imh-d\">")
        append("<div>From: ").append(e(h.fromName)).append(" &lt;").append(e(h.fromAddress)).append("&gt;</div>")
        if (h.to.isNotEmpty()) append("<div>To: ").append(e(h.to.joinToString(", "))).append("</div>")
        if (h.cc.isNotEmpty()) append("<div>Cc: ").append(e(h.cc.joinToString(", "))).append("</div>")
        if (h.bcc.isNotEmpty()) append("<div>Bcc: ").append(e(h.bcc.joinToString(", "))).append("</div>")
        append("</div></details>")
        if (h.attachments.isNotEmpty() || offerImages) {
            append("<div class=\"imh-chips\">")
            for ((index, name) in h.attachments) {
                append("<a class=\"imh-chip\" href=\"").append(ATTACHMENT_SCHEME).append(':').append(index).append("\">&#128206; ")
                append(e(name)).append("</a>")
            }
            if (offerImages) {
                append("<a class=\"imh-chip\" href=\"").append(ACTION_SCHEME).append(':').append(ACTION_LOAD_IMAGES)
                append("\">Load remote images</a>")
            }
            append("</div>")
        }
        append("</div>")
    }

    /** Builds the one document the WebView loads. See the class comment for the guarantees. */
    fun render(src: String, lookup: Lookup = Lookup(), opts: Options = Options()): Rendered {
        val ctx = Ctx(lookup, opts)
        val toks = tokenize(src)
        val body = StringBuilder(src.length + 256)
        var doctype: String? = null
        var skip: String? = null
        var inStyle = false

        for (t in toks) {
            if (skip != null) {
                if (t is Tok.Tag && t.isEnd && t.name == skip) skip = null
                continue
            }
            when (t) {
                is Tok.Doctype -> if (doctype == null) doctype = t.raw
                is Tok.Comment -> Unit
                is Tok.Text -> body.append(if (inStyle) sanitizeCss(t.s, ctx) else t.s)
                is Tok.Tag -> {
                    val name = t.name
                    when {
                        t.isEnd -> {
                            if (name == "style") inStyle = false
                            if (name !in DROP_TAG_ONLY && name !in DROP_WITH_CONTENT) {
                                body.append("</").append(name).append('>')
                            }
                        }
                        name in DROP_WITH_CONTENT -> skip = name
                        name in DROP_TAG_ONLY -> Unit
                        name == "link" -> renderLink(t, ctx, body)
                        else -> {
                            if (name == "style") inStyle = true
                            renderTag(t, ctx, body)
                        }
                    }
                }
            }
        }

        val darkApplied = opts.dark && !ctx.styled
        val head = StringBuilder()
        head.append(doctype ?: "<!DOCTYPE html>")
        head.append("<html><head><meta charset=\"utf-8\">")
        // No initial-scale: with the WebView's overview mode, over-wide fixed layouts shrink to fit
        // while responsive (@media) layouts see the device width.
        head.append("<meta name=\"viewport\" content=\"width=device-width\">")
        head.append("<style>").append(defaultCss(opts, darkApplied))
        if (opts.header != null) head.append(headerCss(opts, darkApplied))
        head.append("</style>")
        // The header is part of the document, so it scrolls with the message and shares its background.
        opts.header?.let { head.append(headerHtml(it, ctx.hasRemote && !opts.allowRemote)) }
        // The head is deliberately left open: the email's own <html>/<head>/<body> tags merge into it.
        return Rendered(head.append(body).toString(), ctx.hasRemote, darkApplied)
    }

    // ================================================================== merging (multi-part bodies)

    internal class DocParts(val doctype: String?, val head: String, val bodyAttrs: String, val body: String)

    private val HEAD_ELEMENTS = setOf("title", "meta", "link", "style", "base", "script", "noscript")

    internal fun splitDocument(src: String): DocParts {
        val toks = tokenize(src)
        val head = StringBuilder()
        val body = StringBuilder()
        var bodyAttrs = ""
        var doctype: String? = null
        var inBody = false
        var headElem: String? = null
        for (t in toks) {
            when (t) {
                is Tok.Doctype -> if (doctype == null) doctype = t.raw
                is Tok.Comment -> Unit
                is Tok.Text -> when {
                    inBody -> body.append(t.s)
                    headElem != null -> head.append(t.s)
                    t.s.isBlank() -> Unit
                    else -> { inBody = true; body.append(t.s) }
                }
                is Tok.Tag -> {
                    val n = t.name
                    when {
                        n == "html" || n == "head" -> Unit
                        n == "body" && !t.isEnd -> {
                            inBody = true
                            bodyAttrs = t.attrs.joinToString("") { a ->
                                " " + a.name + (a.value?.let { "=\"" + it.replace("\"", "&quot;") + "\"" } ?: "")
                            }
                        }
                        n == "body" -> Unit
                        inBody -> body.append(t.raw)
                        headElem != null -> {
                            head.append(t.raw)
                            if (t.isEnd && n == headElem) headElem = null
                        }
                        n in HEAD_ELEMENTS -> {
                            head.append(t.raw)
                            if (!t.isEnd && !t.selfClose && n in RAW_TEXT) headElem = n
                        }
                        else -> { inBody = true; body.append(t.raw) }
                    }
                }
            }
        }
        return DocParts(doctype, head.toString(), bodyAttrs, body.toString())
    }

    /** Joins several HTML documents (e.g. Apple Mail's text parts interleaved with images) into one. */
    fun mergeDocuments(docs: List<String>): String {
        if (docs.size == 1) return docs[0]
        val parts = docs.map { splitDocument(it) }
        return buildString {
            append(parts.firstNotNullOfOrNull { it.doctype } ?: "<!DOCTYPE html>")
            append("<html><head>")
            parts.forEach { append(it.head) }
            append("</head><body").append(parts[0].bodyAttrs).append('>')
            parts.forEachIndexed { i, p -> if (i > 0) append('\n'); append(p.body) }
            append("</body></html>")
        }
    }

    // ================================================================== plain text <-> html

    private val URL_IN_TEXT = Regex("""(?:https?://|www\.)[^\s<>"']+|[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")

    private fun linkify(line: String): String {
        val sb = StringBuilder()
        var last = 0
        for (m in URL_IN_TEXT.findAll(line)) {
            var url = m.value
            // Trailing punctuation belongs to the sentence, not the URL.
            var trimmed = 0
            while (url.isNotEmpty() && url.last() in ".,;:!?)]}>'\"") {
                // Keep a closing paren that balances one inside the URL, e.g. wikipedia links.
                if (url.last() == ')' && url.count { it == '(' } >= url.count { it == ')' }) break
                url = url.dropLast(1); trimmed++
            }
            if (url.isEmpty()) continue
            sb.append(escapeHtml(line.substring(last, m.range.first)))
            val href = when {
                url.startsWith("www.", ignoreCase = true) -> "https://$url"
                url.contains("://") -> url
                else -> "mailto:$url"
            }
            sb.append("<a href=\"").append(escapeHtml(href)).append("\">").append(escapeHtml(url)).append("</a>")
            last = m.range.last + 1 - trimmed
        }
        sb.append(escapeHtml(line.substring(last)))
        return sb.toString()
    }

    /** Turns a plain-text message into an HTML fragment: links, preserved line breaks, quote levels. */
    fun textToHtml(text: String): String {
        val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val sb = StringBuilder()
        sb.append("<div style=\"white-space:pre-wrap;word-wrap:break-word\">")
        var depth = 0
        val quoteStyle = "margin:0 0 0 .8ex;padding-left:1ex;border-left:2px solid #9aa0a6"
        for (raw in lines) {
            var d = 0
            var p = 0
            while (p < raw.length) {
                if (raw[p] == '>') { d++; p++; if (p < raw.length && raw[p] == ' ') p++ } else break
            }
            val content = raw.substring(p)
            while (depth < d) { sb.append("<blockquote style=\"").append(quoteStyle).append("\">"); depth++ }
            while (depth > d) { sb.append("</blockquote>"); depth-- }
            sb.append(linkify(content))
            sb.append('\n')
        }
        while (depth > 0) { sb.append("</blockquote>"); depth-- }
        sb.append("</div>")
        return sb.toString()
    }

    private val BLOCK_TAGS = setOf(
        "p", "div", "tr", "table", "ul", "ol", "li", "h1", "h2", "h3", "h4", "h5", "h6",
        "blockquote", "pre", "hr", "section", "article", "header", "footer", "dl", "dt", "dd",
    )

    private val HIDDEN_STYLE = Regex("""display\s*:\s*none|mso-hide\s*:\s*all|visibility\s*:\s*hidden""", RegexOption.IGNORE_CASE)

    /** Readable plain text from HTML, for reply quoting, forwarding and AI features. */
    fun toPlainText(html: String): String {
        val out = StringBuilder()
        var skipName: String? = null
        var skipDepth = 0
        var inPre = false
        var inDropped = false
        fun newline() {
            if (out.isNotEmpty() && out.last() != '\n') out.append('\n')
        }
        for (t in tokenize(html)) {
            if (skipName != null) {
                if (t is Tok.Tag && t.name == skipName && !t.selfClose) {
                    if (t.isEnd) { skipDepth--; if (skipDepth == 0) skipName = null } else skipDepth++
                }
                continue
            }
            when (t) {
                is Tok.Text -> {
                    if (inDropped) continue
                    val s = decodeEntities(t.s)
                    if (inPre) out.append(s) else {
                        val collapsed = s.replace(Regex("[ \\t\\r\\n\\u000C]+"), " ")
                        val prevSpace = out.isEmpty() || out.last() == ' ' || out.last() == '\n'
                        out.append(if (prevSpace) collapsed.trimStart(' ') else collapsed)
                    }
                }
                is Tok.Tag -> {
                    val n = t.name
                    when {
                        n == "style" || n == "script" || n == "head" || n == "title" -> inDropped = !t.isEnd
                        n == "br" -> out.append('\n')
                        n == "pre" -> { newline(); inPre = !t.isEnd }
                        n == "li" && !t.isEnd -> { newline(); out.append("• ") }
                        (n == "td" || n == "th") && t.isEnd -> out.append(' ')
                        n in BLOCK_TAGS -> newline()
                    }
                    if (!t.isEnd && !t.selfClose && n !in setOf("br", "img", "hr", "meta", "link", "input")) {
                        val st = t.attrs.firstOrNull { it.name == "style" }?.value
                        val hidden = t.attrs.any { it.name == "hidden" } || (st != null && HIDDEN_STYLE.containsMatchIn(st))
                        if (hidden) { skipName = n; skipDepth = 1 }
                    }
                }
                else -> Unit
            }
        }
        return out.toString().replace('\u00A0', ' ')
            .lines().joinToString("\n") { it.trimEnd() }
            .replace(Regex("\n{3,}"), "\n\n").trim()
    }
}
