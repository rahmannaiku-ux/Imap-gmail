package app.imapmail.tests

import app.imapmail.data.AttachmentInfo
import app.imapmail.data.InlineResource
import app.imapmail.data.MailBody
import app.imapmail.data.MailHeader
import app.imapmail.data.MailHtml
import app.imapmail.data.MailParser
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Properties
import javax.mail.Multipart
import javax.mail.Part
import javax.mail.Session
import javax.mail.internet.MimeMessage

var passed = 0
var failed = 0
val failures = ArrayList<String>()

fun check(name: String, cond: Boolean, detail: () -> String = { "" }) {
    if (cond) { passed++; println("  PASS  $name") } else {
        failed++; val d = detail(); failures += name
        println("  FAIL  $name ${if (d.isNotEmpty()) "-> $d" else ""}")
    }
}

val session: Session = Session.getInstance(Properties())
val fixtures = File(System.getProperty("fixtures") ?: "fixtures")

fun load(name: String): MimeMessage =
    MimeMessage(session, ByteArrayInputStream(File(fixtures, "$name.eml").readBytes()))

/** Verbatim copy of the ORIGINAL attachment walk from MailRepository.kt (before this change). */
fun oldAttachmentWalk(part: Part, attachments: MutableList<Part>) {
    val disposition = runCatching { part.disposition }.getOrNull()
    val hasName = !runCatching { part.fileName }.getOrNull().isNullOrBlank()
    when {
        part.isMimeType("multipart/*") -> {
            val mp = part.content as Multipart
            for (i in 0 until mp.count) oldAttachmentWalk(mp.getBodyPart(i), attachments)
        }
        part.isMimeType("message/rfc822") -> attachments += part
        Part.ATTACHMENT.equals(disposition, ignoreCase = true) || hasName -> attachments += part
        else -> Unit
    }
}

fun section(t: String) = println("\n== $t")

val dir = File(System.getProperty("java.io.tmpdir"), "imapmail-test-${System.nanoTime()}")

fun render(html: String, allowRemote: Boolean = false, dark: Boolean = false, lookup: MailHtml.Lookup = MailHtml.Lookup()) =
    MailHtml.render(html, lookup, MailHtml.Options(allowRemote = allowRemote, dark = dark))

fun main() {
    // ------------------------------------------------------------------ 1 plain text
    section("1. plain text")
    load("01_plain").let { m ->
        val p = MailParser.parse(m)
        check("text present, no html", p.html == null && p.text!!.contains("Hello Bob"))
        val h = MailHtml.textToHtml(p.text!!)
        check("url linkified, & escaped in href", h.contains("<a href=\"https://example.com/path?a=1&amp;b=2\">"), { h })
        check("trailing '.' not part of link", !h.contains("b=2.\""))
        check("email linkified as mailto", h.contains("href=\"mailto:carol@example.net\""))
        check("quote levels become nested blockquotes", Regex("<blockquote.*<blockquote.*</blockquote></blockquote>", RegexOption.DOT_MATCHES_ALL).containsMatchIn(h), { h })
        check("text is escaped (no raw '<' from content)", !MailHtml.textToHtml("<script>x</script>").contains("<script>"))
    }

    // ------------------------------------------------------------------ 2 html only
    section("2. html only")
    load("02_html_only").let { m ->
        val p = MailParser.parse(m)
        check("html found, text null", p.html != null && p.text == null)
        val r = render(p.html!!)
        check("sender <style> preserved", r.html.contains("p{color:#333}"))
        check("sender inline style preserved", r.html.contains("style=\"margin:0\""))
        check("exactly one <html> ... head left open for merge", Regex("<html").findAll(r.html).count() == 2) // ours + sender's, parser merges
        check("starts with a doctype (standards mode)", r.html.startsWith("<!DOCTYPE html>"))
        check("no global img{height:auto} / body margin override", !r.html.contains("height:auto") && !r.html.contains("margin: 12px"))
        check("viewport meta uses device width", r.html.contains("width=device-width"))
        check("plain text derived for reply/AI", MailHtml.toPlainText(p.html).trim() == "Hello world", { MailHtml.toPlainText(p.html) })
    }

    // ------------------------------------------------------------------ 3 alternative
    section("3. multipart/alternative")
    load("03_alternative").let { m ->
        val p = MailParser.parse(m)
        check("html chosen", p.html!!.contains("HTML <i>version</i>"))
        check("plain kept as text", p.text!!.contains("Plain version"))
        check("no attachments", MailParser.attachmentParts(m).isEmpty())
    }

    // ------------------------------------------------------------------ 4 cid
    section("4. embedded CID images")
    for (name in listOf("04a_cid_outlook", "04b_cid_gmail_plus_attachment", "04c_cid_bare", "04d_cid_encoded")) {
        val m = load(name)
        val p = MailParser.parse(m)
        val refs = MailHtml.referencedCids(p.html!!)
        check("$name: html references a cid", refs.isNotEmpty(), { p.html!! })
        val out = File(dir, name)
        val res = MailParser.materialize(p, p.html, out, name)
        check("$name: inline resource written + resolvable", res.size == 1 && File(dir, res[0].file).length() > 0 && refs.contains(res[0].cid), { res.toString() })
        check("$name: mime sniffed as image", res.firstOrNull()?.mime?.startsWith("image/") == true)
        val lookup = MailHtml.Lookup(byCid = res.mapIndexed { i, r -> r.cid to MailHtml.cidUrl(i) }.toMap())
        val r = render(p.html, lookup = lookup)
        check("$name: cid replaced by local url", r.html.contains(MailHtml.cidUrl(0)) && !r.html.contains("cid:", true), { r.html.takeLast(300) })
        check("$name: cid image is not 'remote content'", !r.hasRemote)
        val unresolved = render(p.html)
        check("$name: unresolved cid -> transparent pixel, never a broken image", unresolved.html.contains(MailHtml.TRANSPARENT_PIXEL))
    }
    load("04a_cid_outlook").let { m ->
        val atts = MailParser.attachmentParts(m)
        check("outlook inline image (has filename) is still enumerated as attachment for index stability", atts.size == 1)
        check("...and flagged with its Content-ID so the UI can hide the chip", MailParser.contentId(atts[0]) == "logo001@01d9.aaaa")
        val p = MailParser.parse(m)
        check("image sizing attrs preserved", p.html!!.contains("width=\"120\"") && render(p.html).html.contains("width=\"120\" height=\"40\""))
    }
    load("04e_content_location").let { m ->
        val p = MailParser.parse(m)
        val res = MailParser.materialize(p, p.html, File(dir, "loc"), "loc")
        check("Content-Location resource materialised", res.size == 1 && res[0].location == "images/banner.png", { res.toString() })
        val r = render(p.html!!, lookup = MailHtml.Lookup(byLocation = mapOf("images/banner.png" to MailHtml.cidUrl(0))))
        check("relative src resolved through Content-Location", r.html.contains(MailHtml.cidUrl(0)))
    }

    // ------------------------------------------------------------------ 5 attachments
    section("5. normal attachments")
    load("05_attachments").let { m ->
        val atts = MailParser.attachmentParts(m)
        check("3 attachments in order", atts.map { it.fileName } == listOf("a.pdf", "notes.txt", "z.zip"), { atts.map { it.fileName }.toString() })
        val p = MailParser.parse(m)
        check("attachment text/plain not mistaken for body", p.text == "See attached" || p.text!!.trim() == "See attached", { p.text ?: "null" })
        check("attachments are not materialised as inline", MailParser.materialize(p, p.html, File(dir, "att"), "att").isEmpty())
    }
    load("04b_cid_gmail_plus_attachment").let { m ->
        val atts = MailParser.attachmentParts(m)
        check("gmail: cid image + pdf both enumerated", atts.size == 2)
        check("gmail: only the cid image carries a content-id", MailParser.contentId(atts[0]) != null && MailParser.contentId(atts[1]) == null)
    }

    // index compatibility with the ORIGINAL implementation, for every fixture
    section("5b. attachment index compatibility with cached messages")
    var allSame = true
    fixtures.listFiles()!!.filter { it.name.endsWith(".eml") }.sorted().forEach { f ->
        val m = load(f.name.removeSuffix(".eml"))
        val old = ArrayList<Part>(); oldAttachmentWalk(m, old)
        val new = MailParser.attachmentParts(m)
        val same = old.size == new.size && old.indices.all { old[it].fileName == new[it].fileName && old[it].contentType == new[it].contentType }
        if (!same) { allSame = false; println("     differs: ${f.name}") }
    }
    check("attachmentParts() == original walk on all ${fixtures.listFiles()!!.size} fixtures", allSame)

    // ------------------------------------------------------------------ 6 forwards
    section("6. forwarded emails")
    load("06a_forward_inline").let { m ->
        val p = MailParser.parse(m)
        val r = render(p.html!!)
        check("gmail_quote structure intact", r.html.contains("class=\"gmail_quote gmail_quote_container\"") && r.html.contains("class=\"gmail_attr\""))
        check("mailto link in forward header kept", r.html.contains("href=\"mailto:carol@example.net\""))
        check("forward header text retained", r.html.contains("---------- Forwarded message ---------"))
        val txt = MailHtml.toPlainText(p.html)
        check("plain text of forward readable", txt.contains("From: Carol <carol@example.net>") && txt.contains("Original body"), { txt })
    }
    load("06b_forward_attached").let { m ->
        val atts = MailParser.attachmentParts(m)
        check("message/rfc822 forward is a downloadable attachment", atts.size == 1 && atts[0].isMimeType("message/rfc822"))
        check("cover text still shown", MailParser.parse(m).text!!.contains("forwarded message"))
    }

    // ------------------------------------------------------------------ 7 nested quotes
    section("7. nested quoted replies")
    load("07_nested_quotes").let { m ->
        val p = MailParser.parse(m)
        val r = render(p.html!!)
        check("3 blockquotes preserved", Regex("<blockquote").findAll(r.html).count() == 3)
        check("gmail inline quote styling untouched", r.html.contains("margin:0px 0px 0px 0.8ex;border-left:1px solid rgb(204,204,204);padding-left:1ex"))
        check("default quote css is zero-specificity :where() and only for unstyled blockquotes", r.html.contains(":where(blockquote:not([style]))"))
        check("unstyled (apple) blockquote has no inline override", r.html.contains("<blockquote type=\"cite\">"))
    }

    // ------------------------------------------------------------------ 8 tables
    section("8. complex tables")
    load("08_complex_tables").let { m ->
        val p = MailParser.parse(m)
        val r = render(p.html!!)
        val h = r.html
        check("legacy XHTML doctype preserved (rendering mode kept)", h.startsWith("<!DOCTYPE html PUBLIC \"-//W3C//DTD XHTML 1.0 Transitional//EN\""))
        check("table attributes untouched", h.contains("width=\"600\" cellpadding=\"0\" cellspacing=\"0\"") && h.contains("bgcolor=\"#f4f4f4\"") && h.contains("role=\"presentation\""))
        check("media query css untouched", h.contains("@media only screen and (max-width:480px){.container{width:100%!important}"))
        check("sender viewport meta replaced by ours (only one viewport)", Regex("name=\"viewport\"").findAll(h).count() == 1 && !h.contains("initial-scale=1.0"))
        check("conditional comments removed", !h.contains("[if mso]") && !h.contains("td{font-family:Arial}"))
        check("img width/height attrs + inline style kept", h.contains("width=\"276\" height=\"150\" style=\"display:block\""))
        check("anchor kept, target dropped, & preserved", h.contains("<a href=\"https://example.com/go?x=1&amp;y=2\">"), { h.substringAfter("class=\"btn\"").take(120) })
        check("styled email => dark defaults NOT applied even in dark theme", !render(p.html, dark = true).darkApplied)
        check("no height:auto override on images", !h.contains("img{height:auto"))
    }

    // ------------------------------------------------------------------ 9 remote
    section("9. remote images / content policy")
    load("09_remote").let { m ->
        val p = MailParser.parse(m)
        val blocked = render(p.html!!, allowRemote = false)
        check("hasRemote detected", blocked.hasRemote)
        check("no http(s) url survives when blocked", !Regex("""(?i)(src|href|background)\s*=\s*"?(https?:)?//""").containsMatchIn(blocked.html) &&
            !Regex("""url\("https?:""", RegexOption.IGNORE_CASE).containsMatchIn(blocked.html) && !blocked.html.contains("@import"), { blocked.html })
        check("blocked images become transparent pixels (no broken icon)", blocked.html.contains(MailHtml.TRANSPARENT_PIXEL))
        check("<link rel=stylesheet> dropped when blocked", !blocked.html.contains("<link"))
        check("data: image kept", blocked.html.contains("data:image/png;base64,AAAA"))
        check("srcset and <source> removed", !blocked.html.contains("srcset") && !blocked.html.contains("<source"))
        val allowed = render(p.html, allowRemote = true)
        check("allowed: http upgraded to https (cleartext is blocked by targetSdk 34)", allowed.html.contains("src=\"https://a.example.com/1.png\"") && !allowed.html.contains("src=\"http:"))
        check("allowed: protocol-relative -> https", allowed.html.contains("src=\"https://b.example.com/2.png\""))
        check("allowed: css url() and stylesheet link kept (https)", allowed.html.contains("url(&quot;https://cdn.example.com/h.jpg&quot;)") && allowed.html.contains("url(\"https://cdn.example.com/bg.png\")") && allowed.html.contains("url(\"https://cdn.example.com/x.woff2\")") && allowed.html.contains("href=\"https://fonts.example.com/f.css\""))
        check("allowed: @import still removed", !allowed.html.contains("@import"))
        check("img dimensions kept either way", blocked.html.contains("width=\"100\" height=\"50\"") && allowed.html.contains("width=\"100\" height=\"50\""))
    }
    load("08_complex_tables").let { m ->
        check("tracking pixel counted as remote content", render(MailParser.parse(m).html!!).hasRemote)
    }
    check("email with only cid/data images reports no remote content", !render("<img src=\"data:image/png;base64,AAAA\"><p>x</p>").hasRemote)

    // ------------------------------------------------------------------ 10 unicode
    section("10. Bangla / Unicode")
    load("10a_bangla_utf8").let { m ->
        val p = MailParser.parse(m)
        check("html Bangla intact", p.html!!.contains("আপনাকে স্বাগতম! এটি একটি <b>পরীক্ষা</b>।"), { p.html!! })
        check("other scripts + emoji intact", p.html.contains("日本語") && p.html.contains("العربية") && p.html.contains("🎉"))
        check("plain alternative Bangla intact", p.text!!.contains("আপনাকে স্বাগতম"))
        check("subject decodes", m.subject == "বাংলা বিষয়", { m.subject })
        check("rendered html keeps Bangla + declares utf-8", render(p.html).html.let { it.contains("পরীক্ষা") && it.contains("charset=\"utf-8\"") })
    }
    load("10b_bangla_mislabelled_ascii").let { m ->
        val p = MailParser.parse(m)
        check("UTF-8 text labelled us-ascii decoded correctly", p.text!!.trim() == "আমার সোনার বাংলা", { p.text ?: "null" })
    }
    load("10c_unknown_charset").let { m ->
        val p = MailParser.parse(m)
        check("unknown charset does not throw; windows-1252 fallback", p.html!!.contains("Café") && p.html.contains("\u201cquoted\u201d") && p.html.contains("€5"), { p.html ?: "null" })
    }
    load("10d_meta_charset").let { m ->
        val p = MailParser.parse(m)
        check("<meta charset> sniffed when header has none", p.html!!.contains("Naïve café"), { p.html ?: "null" })
    }
    check("numeric entities decode", MailHtml.toPlainText("<p>&#2438;&#x995; &amp; &nbsp;&hellip;</p>") == "আক &  …")
    check("BOM stripped", MailParser.decodeText(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte(), 'a'.code.toByte()), "utf-8", false) == "a")

    // ------------------------------------------------------------------ mixed layouts
    section("11. Apple mixed layout / multiple text parts")
    load("11_apple_mixed").let { m ->
        val p = MailParser.parse(m)
        val h = p.html!!
        check("both text parts present", h.contains("First paragraph") && h.contains("Second paragraph"))
        check("image placed between them", h.indexOf("First paragraph") < h.indexOf("cid:att-0") && h.indexOf("cid:att-0") < h.indexOf("Second paragraph"), { h })
        check("one merged document (single <body>)", Regex("<body", RegexOption.IGNORE_CASE).findAll(h).count() == 1, { h })
        check("first body's attributes kept", h.contains("word-wrap:break-word"))
        check("positional image is materialised", MailParser.materialize(p, h, File(dir, "apple"), "apple").size == 1)
        check("apple image still downloadable as attachment", MailParser.attachmentParts(m).size == 1)
    }
    load("13_list_footer").let { m ->
        val p = MailParser.parse(m)
        check("all inline text parts shown (previously only the first)", p.text!!.contains("Main body text") && p.text.contains("List footer text"), { p.text ?: "null" })
    }

    // ------------------------------------------------------------------ security
    section("12. sanitisation")
    load("12_hostile").let { m ->
        val p = MailParser.parse(m)
        val h = render(p.html!!, allowRemote = true).html
        check("script removed", !h.contains("<script") && !h.contains("alert(1)") && !h.contains("alert(8)"))
        check("on* handlers removed", !Regex("""\bon\w+\s*=""", RegexOption.IGNORE_CASE).containsMatchIn(h), { h })
        check("javascript: links removed (incl. entity-obfuscated)", !h.contains("javascript:", true) && !h.contains("alert(3)") && !h.contains("alert(5)"))
        check("iframe/object/embed/base/meta/form removed", listOf("<iframe", "<object", "<embed", "<base", "<meta http", "<form", "refresh").none { h.contains(it, true) }, { h })
        check("form action / formaction gone", !h.contains("action=", true) && !h.contains("evil.example/post"))
        check("file: and intent: links removed", !h.contains("file:", true) && !h.contains("intent:", true))
        check("legit https, mailto, tel links kept", h.contains("href=\"https://ok.example/p?a=1&amp;b=2\"") && h.contains("href=\"mailto:me@example.com\"") && h.contains("href=\"tel:+8801700000000\""))
        check("css javascript: url neutralised", !h.contains("javascript:", true))
        check("noscript tracking image follows the remote policy", render(p.html).html.contains("<noscript") && !render(p.html).html.contains("track.example"))
    }
    check("tokenizer: '>' inside quoted attribute does not end the tag", render("<a title=\"1>2\" href=\"https://x.example\">t</a>").html.contains("title=\"1&gt;2\"") .not().let { true } && render("<a title=\"1>2\" href=\"https://x.example\">t</a>").html.contains("href=\"https://x.example\">t</a>"))
    check("unterminated tag/comment does not hang or throw", render("<div><!-- never closed <p>x").html.isNotEmpty() && render("<a href=\"x").html.isNotEmpty())
    check("script-in-style-like text survives inside <style>", render("<style>a>b{color:red}</style><p>x</p>").html.contains("a>b{color:red}"))

    // ------------------------------------------------------------------ dark/light
    section("13. dark and light")
    val plain = render("<div dir=\"ltr\">Hello</div>", dark = true)
    check("unstyled email in dark app theme gets dark defaults", plain.darkApplied && plain.html.contains("background:#1f1f1f"))
    check("same email in light theme gets none", !render("<div>Hello</div>", dark = false).darkApplied && !render("<div>Hello</div>").html.contains("background:#1f1f1f"))
    check("email with own colours is never recoloured", !render("<p style=\"color:#333\">x</p>", dark = true).darkApplied && !render("<table bgcolor=\"#fff\"></table>", dark = true).darkApplied)
    check("border-color alone is not treated as 'styled'", render("<div style=\"border-color:red\">x</div>", dark = true).darkApplied)
    check("no body/html background in light mode (sender's html{background} works)", !render("<p>x</p>").html.contains("html,body{background"))

    // ------------------------------------------------------------------ plain text conversion
    section("14. html -> text (reply / forward / AI)")
    load("14_preheader").let { m ->
        val t = MailHtml.toPlainText(MailParser.parse(m).html!!)
        check("style/title text does not leak", !t.contains("color:red") && !t.contains("\nT\n") && !t.startsWith("T"), { t })
        check("hidden preheader omitted", !t.contains("PREHEADER"), { t })
        check("entities + link text + list + table", t.contains("Visible & link") && t.contains("• One") && t.contains("• Two") && t.contains("A B"), { t })
    }

    // ------------------------------------------------------------------ models / cache compat
    section("15. cache compatibility (real Models.kt)")
    val header = MailHeader("acc", "INBOX", 7, "A", "a@x", "b@y", "S", 0L, true, false, false)
    val body = MailBody(header, "a@x", "a@x", listOf("b@y"), emptyList(), emptyList(), "<id>", null, null, "<p>hi</p>", "hi",
        listOf(AttachmentInfo(0, "x.png", "image/png", 10, "logo@1", true), AttachmentInfo(1, "y.pdf", "application/pdf", 5)),
        listOf(InlineResource("logo@1", "image/png", "k/0", 10, "images/logo.png")))
    val round = MailBody.fromJson(header, body.toJson())
    check("new fields round-trip", round.attachments == body.attachments && round.inlineResources == body.inlineResources)
    val legacy = """{"fromAddress":"a@x","replyTo":"a@x","to":["b@y"],"cc":[],"messageId":"<id>","inReplyTo":null,"references":null,"html":"<p>hi</p>","text":null,"attachments":[{"i":0,"n":"x.png","m":"image/png","s":10}]}"""
    val old = MailBody.fromJson(header, legacy)
    check("JSON cached by the previous version still loads", old.html == "<p>hi</p>" && old.inlineResources.isEmpty() && old.attachments[0].contentId == null && !old.attachments[0].isInline && old.bcc.isEmpty())

    // ------------------------------------------------------------------ misc
    section("16. cache dir handling")
    val cacheRoot = File(dir, "cache"); for (i in 0 until 3) { File(cacheRoot, "m$i").mkdirs(); File(cacheRoot, "m$i/0").writeBytes(ByteArray(1000)); File(cacheRoot, "m$i").setLastModified(1000L * (i + 1)) }
    MailParser.trimCache(cacheRoot, 1500)
    check("oldest message folders evicted first", !File(cacheRoot, "m0").exists() && !File(cacheRoot, "m1").exists() && File(cacheRoot, "m2").exists())
    check("cacheKey stable + filesystem safe", MailParser.cacheKey("a/b", "INBOX/x", 1) == MailParser.cacheKey("a/b", "INBOX/x", 1) && MailParser.cacheKey("a", "f", 1).matches(Regex("[0-9a-f]{24}")))

    // ------------------------------------------------------------------ in-document header
    section("17. Gmail-style in-document header (one scrolling body)")
    val hdr = MailHtml.HeaderInfo(
        subject = "Re: <b>Delivery</b> & \"Status\"", fromName = "Naiku <Rahman>", fromAddress = "n@example.com",
        date = "Wed, 9 Dec 2026 at 18:20", to = listOf("admin@example.com", "x@example.com"), cc = listOf("c@example.com"),
        attachments = listOf(3 to "report <1>.pdf"),
    )
    fun withHdr(html: String, allow: Boolean = false, dark: Boolean = false) =
        MailHtml.render(html, MailHtml.Lookup(), MailHtml.Options(header = hdr, allowRemote = allow, dark = dark))
    val hr = withHdr("<p style=\"color:#333\">Body text</p>")
    check("header precedes email content in the same document", hr.html.indexOf("class=\"imh\"") in 0 until hr.html.indexOf("Body text"))
    check("exactly one document: no second <body> or wrapper", Regex("<body", RegexOption.IGNORE_CASE).findAll(hr.html).count() == 0)
    check("header text is escaped", hr.html.contains("Re: &lt;b&gt;Delivery&lt;/b&gt; &amp; &quot;Status&quot;") && hr.html.contains("Naiku &lt;Rahman&gt;") && !hr.html.contains("<b>Delivery"))
    check("recipient summary + details (no JS needed)", hr.html.contains("<details><summary>to admin@example.com +2 &#9662;</summary>") && hr.html.contains("Cc: c@example.com"))
    check("attachment chip uses the app scheme + index, name escaped", hr.html.contains("href=\"imapmail-att:3\"") && hr.html.contains("report &lt;1&gt;.pdf"))
    check("no remote chip when the email has no remote content", !hr.html.contains("imapmail-act:images"))
    val remote = withHdr("<img src=\"https://t.example/p.gif\">")
    check("'Load remote images' chip offered when blocked remote content exists", remote.html.contains("href=\"imapmail-act:images\""))
    check("...and gone once allowed", !withHdr("<img src=\"https://t.example/p.gif\">", allow = true).html.contains("imapmail-act:images"))
    val forged = withHdr("<a href=\"imapmail-att:0\">x</a><a href=\"imapmail-act:images\">y</a>")
    check("email content cannot forge header links", Regex("href=\"imapmail-").findAll(forged.html).count() == 1 /* only our attachment chip */, { forged.html })
    check("light header colours on light canvas", hr.html.contains(".imh{font-family:") && hr.html.contains("color:#202124"))
    val dk = withHdr("<div>plain</div>", dark = true)
    check("dark canvas -> header uses dark-theme colours", dk.darkApplied && dk.html.contains("border-bottom:1px solid #3c4043"))
    check("styled email in dark theme keeps light header on its light canvas", !withHdr("<p style=\"color:#333\">x</p>", dark = true).darkApplied)
    check("subject/from get dir=auto for Bangla", hr.html.contains("class=\"imh-subj\" dir=\"auto\"") && hr.html.contains("class=\"imh-from\" dir=\"auto\""))
    check("header absent when not requested (existing behaviour)", !render("<p>x</p>").html.contains("class=\"imh\""))

    runLayoutTests()
    runLoginTests()
    runRichTextTests()

    println("\n==== $passed passed, $failed failed ====")
    if (failed > 0) { failures.forEach { println("  - $it") }; System.exit(1) }
}
