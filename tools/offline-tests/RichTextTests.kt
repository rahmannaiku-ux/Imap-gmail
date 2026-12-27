package app.imapmail.tests

import app.imapmail.data.RichText

fun runRichTextTests() {
    section("29. rich compose: markers -> plain + HTML")

    check("no markers means no HTML part (sent as plain text, as before)",
        !RichText.hasFormatting("Hello - world\n> quoted\n2 * 3 = 6 and a_b_c"))
    check("bold, italic and link markers are detected",
        RichText.hasFormatting("a **b** c") && RichText.hasFormatting("a __b__ c") && RichText.hasFormatting("[t](https://x.com)"))
    check("markers with spaces inside are not formatting (** not bold **)", !RichText.hasFormatting("** not bold **"))

    check("plain text drops the markers and keeps link addresses",
        RichText.toPlain("Hi **Sam**, see [the site](https://x.com/a?b=1) __now__") == "Hi Sam, see the site (https://x.com/a?b=1) now")
    check("a link whose text is its own address is not repeated",
        RichText.toPlain("[https://x.com](https://x.com)") == "https://x.com")

    val html = RichText.toHtml("Hi **Sam** & <you>\n- one\n- __two__\n\n> quoted **x**\nBye https://x.com/a__b__c.")
    println("     html: $html")
    check("bold becomes <b> and HTML is escaped", html.contains("<b>Sam</b>") && html.contains("&amp; &lt;you&gt;"))
    check("bullets become a list", html.contains("<ul") && html.contains("<li>one</li>") && html.contains("<li><i>two</i></li>"))
    check("quoted lines become a blockquote", html.contains("<blockquote") && html.contains("quoted <b>x</b>"))
    check("a bare address becomes a link, trailing full stop stays outside, underscores inside it are untouched",
        html.contains("<a href=\"https://x.com/a__b__c\">https://x.com/a__b__c</a>."), { html })
    check("[text](url) becomes an anchor", RichText.toHtml("[Site](https://x.com?a=1&b=2)").contains("<a href=\"https://x.com?a=1&amp;b=2\">Site</a>"))
    check("script tags typed by the user are escaped, never passed through", !RichText.toHtml("<script>alert(1)</script> **x**").contains("<script"))
    check("Bangla text survives untouched", RichText.toHtml("\u0986\u09AE\u09BF **\u09AD\u09BE\u09B2\u09CB** \u0986\u099B\u09BF").contains("\u0986\u09AE\u09BF <b>\u09AD\u09BE\u09B2\u09CB</b> \u0986\u099B\u09BF"))

    section("30. rich compose: toolbar edits")
    var e = RichText.toggleWrap("hello world", 6, 11, "**")
    check("bold wraps the selection and keeps it selected", e.text == "hello **world**" && e.selStart == 8 && e.selEnd == 13, { e.toString() })
    e = RichText.toggleWrap(e.text, e.selStart, e.selEnd, "**")
    check("bold again removes the markers", e.text == "hello world" && e.selStart == 6 && e.selEnd == 11, { e.toString() })
    e = RichText.toggleWrap("hello **world**", 6, 15, "**")
    check("selecting the markers too also toggles them off", e.text == "hello world", { e.toString() })
    e = RichText.toggleWrap("ab", 1, 1, "__")
    check("with nothing selected the pair is inserted and the cursor sits between", e.text == "a____b" && e.selStart == 3 && e.selEnd == 3, { e.toString() })
    e = RichText.insertLink("see here now", 4, 8, "https://x.com")
    check("a link uses the selection as its text", e.text == "see [here](https://x.com) now" && e.selStart == e.selEnd, { e.toString() })
    e = RichText.insertLink("go ", 3, 3, "https://x.com")
    check("with no selection the address is the text", e.text == "go [https://x.com](https://x.com)", { e.toString() })
    e = RichText.toggleBullets("one\ntwo\nthree", 2, 6)
    check("bullets apply to every touched line", e.text == "- one\n- two\nthree", { e.toString() })
    e = RichText.toggleBullets(e.text, 0, 11)
    check("and come off again when all are bullets", e.text == "one\ntwo\nthree", { e.toString() })

    section("31. rich compose: editor highlighting")
    val sp = RichText.spans("a **b** [c](https://x.com)")
    check("spans mark bold text, link text and markers",
        sp.any { it.kind == RichText.Kind.BOLD && it.start == 4 && it.end == 5 } &&
            sp.any { it.kind == RichText.Kind.LINK_TEXT } && sp.count { it.kind == RichText.Kind.MARKER } == 5, { sp.toString() })
    check("every span lies inside the text", sp.all { it.start >= 0 && it.end <= 26 && it.end > it.start })
}
