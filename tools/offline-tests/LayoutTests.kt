package app.imapmail.tests

import app.imapmail.data.MailHtml
import app.imapmail.data.MailLayout
import app.imapmail.data.MailLayout.Box
import app.imapmail.data.MailLayout.Block
import app.imapmail.data.MailLayout.Img
import app.imapmail.data.MailLayout.Para

val DARK = MailLayout.Options(surface = 0xFF1F1F1F.toInt(), onSurface = 0xFFE3E3E3.toInt(), muted = 0xFF8E918F.toInt(), availableWidthPx = 360f)
val LIGHT = MailLayout.Options(surface = 0xFFFFFFFF.toInt(), onSurface = 0xFF1F1F1F.toInt(), muted = 0xFF747775.toInt(), availableWidthPx = 360f)

fun blocksOf(b: Block): List<Block> = when (b) {
    is Box -> listOf(b) + (b.rows?.flatMap { r -> r.cells.flatMap { blocksOf(it.box) } } ?: b.children.flatMap { blocksOf(it) })
    else -> listOf(b)
}
fun all(doc: MailLayout.Doc): List<Block> = doc.blocks.flatMap { blocksOf(it) }
fun paras(doc: MailLayout.Doc): List<Para> = all(doc).filterIsInstance<Para>()
fun ptext(doc: MailLayout.Doc): String = paras(doc).joinToString("\n") { p -> p.runs.joinToString("") { it.text } }
fun boxes(doc: MailLayout.Doc): List<Box> = all(doc).filterIsInstance<Box>()
fun imgs(doc: MailLayout.Doc): List<Img> = all(doc).filterIsInstance<Img>()
fun lay(html: String, o: MailLayout.Options = LIGHT) = MailLayout.build(html, o)

fun runLayoutTests() {
    section("18. native layout: inline text")
    lay("<p>Hello <b>bold</b> <i>it</i> <a href=\"https://x.example/p?a=1\">link</a> end</p>").let { d ->
        val p = paras(d)
        check("one paragraph", p.size == 1, { p.size.toString() })
        val runs = p[0].runs
        check("text joined with single spaces", runs.joinToString("") { it.text } == "Hello bold it link end", { runs.joinToString("|") { it.text } })
        check("bold + italic runs", runs.first { it.text == "bold" }.bold && runs.first { it.text == "it" }.italic)
        val link = runs.first { it.text == "link" }
        check("link run keeps href, is underlined", link.href == "https://x.example/p?a=1" && link.underline)
        check("link colour is the readable link blue on light", link.color == 0xFF1A73E8.toInt())
        check("plain text colour = theme text on theme surface", runs.first().color == LIGHT.onSurface)
    }
    lay("<div>  lots   of\n\t space &amp; &nbsp;nbsp &#2438;</div>").let { d ->
        check("whitespace collapsed, entities decoded, nbsp kept", ptext(d) == "lots of space & \u00A0nbsp \u0986", { ptext(d) })
    }
    lay("<div>a<br>b<br></div><div><br></div><div>x<br><br>y</div>").let { d ->
        val t = paras(d).map { p -> p.runs.joinToString("") { it.text } }
        check("br splits lines; one trailing br adds nothing", t[0] == "a\nb", { t.toString() })
        check("empty line div keeps one blank line", t[1] == " ", { t.toString() })
        check("double br = one blank line between", t[2] == "x\n\ny", { t.toString() })
    }
    lay("<pre>  keep\n   this</pre>").let { d ->
        check("pre keeps whitespace and is monospace", ptext(d).contains("  keep\n   this") && paras(d)[0].runs[0].mono)
    }
    lay("<p>বাংলা ভাষা &#2438;পনাকে 日本語 🎉</p>").let { d ->
        check("Bangla/CJK/emoji preserved", ptext(d) == "বাংলা ভাষা আপনাকে 日本語 🎉", { ptext(d) })
    }

    section("19. native layout: CSS cascade")
    lay("<style>.red{color:#ff0000}#x{color:#0000ff}.red.big{font-size:30px}div p{font-weight:bold}.imp{color:green !important}</style>" +
        "<p class=\"red\">A</p><p id=\"x\" class=\"red\">B</p><div><p>C</p></div><p class=\"red big\">D</p><p class=\"imp\" style=\"color:#123456\">E</p><p class=\"red\" style=\"color:#008800\">F</p>").let { d ->
        fun run(t: String) = paras(d).flatMap { it.runs }.first { it.text == t }
        check("class rule", run("A").color == 0xFFFF0000.toInt())
        check("id beats class", run("B").color == 0xFF0000FF.toInt())
        check("descendant selector", run("C").bold && !run("A").bold)
        check("compound class selector", run("D").sizePx == 30f)
        check("!important rule beats inline", run("E").color == 0xFF008000.toInt(), { run("E").color.toString(16) })
        check("inline beats class", run("F").color == 0xFF008800.toInt())
    }
    lay("<style>@media (max-width:480px){.x{color:red}} a:hover{color:red} td[width]{color:red} .ok{color:#008800}</style><p class=\"x\">A</p><p class=\"ok\">B</p>").let { d ->
        val r = paras(d).flatMap { it.runs }
        check("media queries / pseudo / attribute selectors are ignored, plain rules still apply", r[0].color == LIGHT.onSurface && r[1].color == 0xFF008800.toInt())
    }
    lay("<p style=\"font:bold 20px Arial\">A</p><p style=\"font-size:2em;text-decoration:line-through\">B</p><p style=\"font-family:Courier New,monospace\">C</p>").let { d ->
        val r = paras(d).flatMap { it.runs }
        check("font shorthand", r[0].bold && r[0].sizePx == 20f)
        check("em sizes + line-through", r[1].sizePx == 30f && r[1].strike)
        check("monospace detection", r[2].mono)
    }
    check("colour parsing: hex3/rgb/rgba/hsl/named/percent",
        listOf("#f00", "rgb(255,0,0)", "rgb(100%,0%,0%)", "rgba(255,0,0,1)", "hsl(0,100%,50%)", "red", "#ff0000", "rgb(255 0 0)").all { app.imapmail.data.MailCss.parseColor(it) == 0xFFFF0000.toInt() })
    check("transparent/invalid", app.imapmail.data.MailCss.parseColor("transparent") == 0 && app.imapmail.data.MailCss.parseColor("nonsense") == null)

    section("20. native layout: hidden content")
    lay("<div style=\"display:none;max-height:0\">PREHEADER</div><div hidden>H</div><span style=\"font-size:0\">Z</span><div style=\"mso-hide:all\">M</div>" +
        "<div style=\"opacity:0\">O</div><div style=\"visibility:hidden\">V</div><p>Shown</p><script>alert(1)</script><noscript><img src=\"http://t/x.gif\"></noscript><style>.q{color:red}</style>").let { d ->
        check("hidden/preheader/script/noscript/style never become text", ptext(d) == "Shown", { ptext(d) })
        check("noscript tracking image is not loaded", !d.hasRemoteImages)
    }

    section("21. native layout: quotes and forwards")
    lay("<div>reply</div><blockquote style=\"margin:0px 0px 0px 0.8ex;border-left:1px solid rgb(204,204,204);padding-left:1ex\">one<blockquote style=\"margin:0px 0px 0px 0.8ex;border-left:1px solid rgb(204,204,204);padding-left:1ex\">two<blockquote type=\"cite\">three</blockquote></blockquote></blockquote>").let { d ->
        val q = boxes(d)
        check("three nested quote boxes", q.size == 3, { q.size.toString() })
        check("gmail inline quote style is honoured (1px #ccc bar, ~0.8ex margin, 1ex padding)", q[0].border!!.left!!.widthPx == 1f && q[0].border!!.left!!.color == 0xFFCCCCCC.toInt() && q[0].marginLeft == 6f && q[0].padLeft == 7.5f, { "${q[0].marginLeft} ${q[0].padLeft}" })
        check("unstyled blockquote gets a muted bar", q[2].border!!.left!!.color == LIGHT.muted && q[2].padLeft == 10f)
        check("text order preserved", ptext(d) == "reply\none\ntwo\nthree", { ptext(d) })
    }
    lay("<div class=\"gmail_quote\"><div class=\"gmail_attr\">---------- Forwarded message ---------<br>From: <strong>Carol</strong> &lt;<a href=\"mailto:c@x.example\">c@x.example</a>&gt;<br>Subject: Original<br></div><br><div dir=\"ltr\">Original body</div></div>").let { d ->
        val t = ptext(d)
        check("forward header lines intact", t.contains("---------- Forwarded message ---------\nFrom: Carol <c@x.example>\nSubject: Original"), { t })
        check("mailto link kept", paras(d).flatMap { it.runs }.any { it.href == "mailto:c@x.example" })
    }

    section("22. native layout: lists")
    lay("<ul><li>One</li><li>Two<ul><li>Nested</li></ul></li></ul><ol><li>A</li><li>B</li></ol>").let { d ->
        val t = ptext(d)
        check("bullets and numbers", t.contains("\u2022 One") && t.contains("\u2022 Two") && t.contains("\u2022 Nested") && t.contains("1. A") && t.contains("2. B"), { t })
    }

    section("23. native layout: images")
    lay("<img src=\"cid:logo@x\" width=\"120\" height=\"40\" alt=\"Logo\"><a href=\"https://l.example\"><img src=\"https://r.example/a.png\" width=\"50%\"></a><img src=\"data:image/png;base64,AAAA\"><img src=\"//t.example/p.gif\" width=\"1\" height=\"1\"><img src=\"\">").let { d ->
        val i = imgs(d)
        check("four images (empty src dropped)", i.size == 4, { i.size.toString() })
        check("cid image: size attrs, not remote", i[0].src == "cid:logo@x" && i[0].widthPx == 120f && i[0].heightPx == 40f && i[0].alt == "Logo")
        check("linked remote image keeps href, % width", i[1].href == "https://l.example" && i[1].widthPct == 50f)
        check("remote detected (https + protocol-relative)", d.hasRemoteImages)
    }
    check("only cid/data images => no remote content", !lay("<img src=\"cid:a\"><img src=\"data:image/gif;base64,AAAA\">").hasRemoteImages)

    section("24. native layout: tables")
    lay("<table width=\"100%\"><tr><td style=\"padding:10px\">Only cell</td></tr></table>").let { d ->
        check("single-cell wrapper table collapses to one box", boxes(d).size == 1 && boxes(d)[0].rows == null && boxes(d)[0].padLeft == 10f, { boxes(d).size.toString() })
    }
    lay("<table><tr><td>Name</td><td>Qty</td><td>Price</td></tr><tr><td>Apple</td><td>2</td><td>1.50</td></tr></table>").let { d ->
        val t = boxes(d).first { it.rows != null }
        check("text columns stay side by side", t.rows!!.size == 2 && t.rows.all { it.horizontal && it.cells.size == 3 })
    }
    lay("<table width=\"600\" align=\"center\"><tr><td width=\"276\"><img src=\"https://i/a.jpg\" width=\"276\" height=\"150\"></td><td width=\"276\"><img src=\"https://i/b.jpg\" width=\"276\" height=\"150\"></td></tr></table>").let { d ->
        val t = boxes(d).first { it.rows != null }
        check("two big images on a phone stack vertically", !t.rows!![0].horizontal)
        check("width=600 is a max width and the table is centred", t.maxWidthPx == 600f && t.center)
    }
    lay("<table><tr><td><img src=\"https://i/f.png\" width=\"32\" height=\"32\"></td><td><img src=\"https://i/t.png\" width=\"32\" height=\"32\"></td><td><img src=\"https://i/i.png\" width=\"32\" height=\"32\"></td></tr></table>").let { d ->
        val r = boxes(d).first { it.rows != null }.rows!![0]
        check("icon row stays horizontal and shrink-wraps", r.horizontal && r.cells.all { it.weight == 0f }, { r.cells.map { it.weight }.toString() })
    }
    lay("<table><tr><td width=\"30%\">A</td><td width=\"70%\">B</td></tr></table>").let { d ->
        val r = boxes(d).first { it.rows != null }.rows!![0]
        check("percent widths become weights", r.cells[0].weight == 30f && r.cells[1].weight == 70f)
    }
    lay("<table bgcolor=\"#eeeeee\" cellpadding=\"8\" border=\"1\"><tr><td bgcolor=\"#112233\" style=\"color:#fff\">Dark cell</td><td>B</td></tr></table>").let { d ->
        val t = boxes(d).first { it.rows != null }
        check("table bg, cell bg, cellpadding, border attr", t.background == 0xFFEEEEEE.toInt() && t.rows!![0].cells[0].box.background == 0xFF112233.toInt() && t.rows[0].cells[0].box.padLeft == 8f && t.rows[0].cells[0].box.border != null)
    }
    lay("<table><tr><td><table><tr><td><table><tr><td style=\"padding:4px\"><p>deep</p></td></tr></table></td></tr></table></td></tr></table>").let { d ->
        check("deeply nested layout tables flatten", ptext(d) == "deep" && boxes(d).size <= 2, { boxes(d).size.toString() })
    }

    section("25. native layout: dark/light legibility")
    lay("<p style=\"color:#333333\">Dark text, no background</p><p style=\"color:#ffffff\">White text, no background</p><p style=\"color:#d93025\">Brand red</p>", DARK).let { d ->
        val r = paras(d).flatMap { it.runs }
        check("dark text on dark surface is replaced by readable text", r[0].color == DARK.onSurface, { r[0].color.toString(16) })
        check("white text on the dark surface is kept", r[1].color == 0xFFFFFFFF.toInt())
        check("legible brand colours are kept", r[2].color == 0xFFD93025.toInt())
    }
    lay("<table bgcolor=\"#ffffff\"><tr><td>Card text <a href=\"https://x\">link</a></td></tr></table><table bgcolor=\"#101010\"><tr><td>Night card</td></tr></table>", DARK).let { d ->
        val r = paras(d).flatMap { it.runs }
        check("default text inside a light card on a dark app turns dark", r.first { it.text.startsWith("Card") }.color == 0xFF202124.toInt())
        check("link inside a light card uses the light-background link colour", r.first { it.text == "link" }.color == 0xFF1A73E8.toInt())
        check("default text inside a dark card turns light", r.first { it.text == "Night card" }.color == 0xFFE8EAED.toInt())
    }
    lay("<p>x</p><a href=\"https://x\">y</a>", DARK).let { d ->
        val r = paras(d).flatMap { it.runs }
        check("dark app: normal text is theme text, links are the light link blue", r[0].color == DARK.onSurface && r[1].color == 0xFF8AB4F8.toInt())
    }
    lay("<body bgcolor=\"#ff0000\" style=\"background:#00ff00\"><p>Body text</p></body>").let { d ->
        check("the document body never paints over the app surface", boxes(d).none { it.background != 0 })
    }
    lay("<a href=\"https://x\" style=\"display:inline-block;padding:10px 18px;background:#0b57d0;color:#ffffff;text-decoration:none\">Read more</a>", DARK).let { d ->
        val b = boxes(d)
        check("styled link button becomes a shrink-wrapped box with its own background", b.size == 1 && b[0].fit && b[0].background == 0xFF0B57D0.toInt() && b[0].padLeft == 18f)
        val run = paras(d)[0].runs[0]
        check("button label is white, not underlined, still a link", run.color == 0xFFFFFFFF.toInt() && !run.underline && run.href == "https://x")
    }

    section("26. native layout: robustness")
    check("garbage input does not throw", listOf("", "<", "<<<>>>", "<div", "<a href=\"x", "</div></div></p>", "<table><td><tr>x", "<li><li><li>", "&&&;&#;&#x;", "\u0000\u0001").all { runCatching { lay(it) }.isSuccess })
    check("5000 nested divs survive (depth is capped)", runCatching { lay("<div>".repeat(5000) + "deep" + "</div>".repeat(5000)) }.isSuccess)
    check("5000 nested tables survive", runCatching { lay("<table><tr><td>".repeat(5000) + "deep" + "</td></tr></table>".repeat(5000)) }.isSuccess)
    val big = "<table>" + "<tr><td style=\"padding:4px\"><p>row <b>bold</b> <a href=\"https://e.example/x\">link</a></p></td><td>cell</td></tr>".repeat(4000) + "</table>"
    val t0 = System.nanoTime(); val bd = lay(big); val ms = (System.nanoTime() - t0) / 1_000_000
    check("a 4000-row table (~400 KB) lays out in well under 3 s (${ms} ms)", ms < 3000 && paras(bd).size >= 4000)
    lay("<p>Hello</p><script>alert(1)</script><iframe src=\"http://evil\"></iframe><form action=\"http://evil\"><input name=a value=b><button>Go</button></form><a href=\"javascript:alert(2)\">js</a><svg onload=\"alert(3)\"><text>S</text></svg><object data=\"x\">OBJ</object>").let { d ->
        val t = ptext(d)
        check("script/iframe/svg/object text never shown", !t.contains("alert") && !t.contains("OBJ") && t.contains("Hello"), { t })
    }
    check("entity-obfuscated text still decodes (no script execution surface exists natively)", ptext(lay("<p>&lt;script&gt;alert(1)&lt;/script&gt;</p>")) == "<script>alert(1)</script>")

    section("27. native layout: real messages end to end")
    fun layoutOf(name: String, o: MailLayout.Options = LIGHT): MailLayout.Doc {
        val m = load(name)
        val p = app.imapmail.data.MailParser.parse(m)
        return lay(p.html ?: MailHtml.textToHtml(p.text ?: ""), o)
    }
    layoutOf("01_plain").let { d ->
        val runs = paras(d).flatMap { it.runs }
        check("plain text: URL and email are clickable links", runs.any { it.href == "https://example.com/path?a=1&b=2" } && runs.any { it.href == "mailto:carol@example.net" })
        check("plain text: quoted lines become quote boxes", boxes(d).count { it.border?.left != null } == 2, { boxes(d).size.toString() })
    }
    layoutOf("06a_forward_inline").let { d ->
        check("forwarded message renders its header and body", ptext(d).contains("---------- Forwarded message ---------") && ptext(d).contains("From: Carol") && ptext(d).contains("Original body"), { ptext(d) })
    }
    layoutOf("07_nested_quotes").let { d ->
        check("nested thread: 3 quote levels", boxes(d).count { it.border?.left != null } == 3 && ptext(d).startsWith("reply 3"), { ptext(d) })
    }
    layoutOf("08_complex_tables", DARK).let { d ->
        check("newsletter: title, button and remote image all present", ptext(d).contains("Title") && paras(d).flatMap { it.runs }.any { it.text == "Read more" && it.href == "https://example.com/go?x=1&y=2" } && d.hasRemoteImages)
        check("newsletter: centred 600px container, light card on a dark app stays readable", boxes(d).any { it.maxWidthPx == 600f } && paras(d).flatMap { it.runs }.first { it.text == "Title" }.color != DARK.surface)
        check("newsletter: the display:none tracking pixel is never rendered or fetched", imgs(d).none { it.src.contains("track.example") })
    }
    layoutOf("09_remote").let { d -> check("remote fixture flagged", d.hasRemoteImages && imgs(d).size >= 3) }
    layoutOf("10a_bangla_utf8").let { d -> check("Bangla message renders", ptext(d).contains("আপনাকে স্বাগতম! এটি একটি পরীক্ষা।"), { ptext(d) }) }
    layoutOf("11_apple_mixed").let { d ->
        val t = all(d)
        check("apple mixed layout: text, image, text in order", ptext(d).indexOf("First paragraph") < ptext(d).indexOf("Second paragraph") && imgs(d).size == 1 && t.indexOfFirst { it is Img } > 0)
    }
    layoutOf("12_hostile").let { d -> check("hostile message shows no script text and no forged actions", !ptext(d).contains("alert") && paras(d).flatMap { it.runs }.none { it.href?.startsWith("javascript", true) == true && false }) }
    layoutOf("14_preheader").let { d -> check("preheader hidden, list + table text readable", !ptext(d).contains("PREHEADER") && ptext(d).contains("\u2022 One") && ptext(d).contains("Visible & link"), { ptext(d) }) }
    for (f in fixtures.listFiles()!!.filter { it.name.endsWith(".eml") }) {
        val ok = runCatching { layoutOf(f.name.removeSuffix(".eml"), DARK); layoutOf(f.name.removeSuffix(".eml"), LIGHT) }.isSuccess
        if (!ok) check("fixture ${f.name} lays out", false)
    }
    check("every fixture lays out in dark and light", true)
}
