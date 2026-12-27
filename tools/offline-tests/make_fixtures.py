#!/usr/bin/env python3
"""Generates the .eml fixtures used by the offline tests (no network, stdlib only)."""
import base64, os, zlib
from email.message import EmailMessage
from email.policy import SMTP
from email.mime.multipart import MIMEMultipart
from email.mime.text import MIMEText
from email.mime.image import MIMEImage
from email.mime.application import MIMEApplication

OUT = os.path.join(os.path.dirname(__file__), "fixtures")
os.makedirs(OUT, exist_ok=True)

# 1x1 PNG / GIF / JPEG-ish magic payloads (valid PNG so sniffing is exercised)
PNG = base64.b64decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==")
GIF = base64.b64decode("R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7")

def hdr(m, subj):
    m["From"] = "Alice Example <alice@example.com>"
    m["To"] = "bob@example.org"
    m["Subject"] = subj
    m["Date"] = "Mon, 07 Dec 2026 10:00:00 +0000"
    m["Message-ID"] = "<%s@example.com>" % zlib.crc32(subj.encode())
    return m

def save(name, msg):
    data = msg.as_bytes() if hasattr(msg, "as_bytes") else msg.encode()
    open(os.path.join(OUT, name + ".eml"), "wb").write(data)

# 01 plain text ---------------------------------------------------------
m = EmailMessage(policy=SMTP); hdr(m, "Plain text")
m.set_content("Hello Bob,\r\n\r\nSee https://example.com/path?a=1&b=2 or mail carol@example.net.\r\n\r\n> quoted line\r\n> > nested quote\r\n\r\nBye\r\n")
save("01_plain", m)

# 02 html only ----------------------------------------------------------
m = EmailMessage(policy=SMTP); hdr(m, "HTML only")
m.set_content("<html><head><style>p{color:#333}</style></head><body><p style=\"margin:0\">Hello <b>world</b></p></body></html>", subtype="html")
save("02_html_only", m)

# 03 multipart/alternative ----------------------------------------------
m = EmailMessage(policy=SMTP); hdr(m, "Alternative")
m.set_content("Plain version of the message")
m.add_alternative("<div dir=\"ltr\">HTML <i>version</i> of the message</div>", subtype="html")
save("03_alternative", m)

# 04a Outlook style: related[ alternative[plain,html], image(inline; filename; cid) ] ---
root = MIMEMultipart("related"); hdr(root, "Outlook inline image")
alt = MIMEMultipart("alternative")
alt.attach(MIMEText("Logo below", "plain", "utf-8"))
alt.attach(MIMEText('<html><body><p>Logo below</p><img src="cid:logo001@01D9.AAAA" width="120" height="40" alt="Logo"></body></html>', "html", "utf-8"))
root.attach(alt)
img = MIMEImage(PNG, "png"); img.add_header("Content-ID", "<logo001@01D9.AAAA>")
img.add_header("Content-Disposition", "inline", filename="image001.png")
root.attach(img)
save("04a_cid_outlook", root)

# 04b Gmail style: mixed[ related[ alternative, image(inline;filename;cid) ], attachment ] ---
root = MIMEMultipart("mixed"); hdr(root, "Gmail cid + attachment")
rel = MIMEMultipart("related")
alt = MIMEMultipart("alternative")
alt.attach(MIMEText("Photo", "plain", "utf-8"))
alt.attach(MIMEText('<div dir="ltr">Photo:<br><img src="cid:ii_abc123" alt="p.png" width="300" height="200"><br></div>', "html", "utf-8"))
rel.attach(alt)
img = MIMEImage(PNG, "png"); img.add_header("Content-ID", "<ii_abc123>"); img.add_header("X-Attachment-Id", "ii_abc123")
img.add_header("Content-Disposition", "inline", filename="p.png")
rel.attach(img)
root.attach(rel)
pdf = MIMEApplication(b"%PDF-1.4 fake", "pdf"); pdf.add_header("Content-Disposition", "attachment", filename="report.pdf")
root.attach(pdf)
save("04b_cid_gmail_plus_attachment", root)

# 04c cid image WITHOUT filename/disposition (previously silently dropped) ------
root = MIMEMultipart("related"); hdr(root, "Bare cid image")
root.attach(MIMEText('<html><body><img src="cid:bare-1"></body></html>', "html", "utf-8"))
img = MIMEImage(GIF, "gif"); img.add_header("Content-ID", "<bare-1>")
root.attach(img)
save("04c_cid_bare", root)

# 04d percent-encoded / upper-case cid -----------------------------------
root = MIMEMultipart("related"); hdr(root, "cid case and encoding")
root.attach(MIMEText('<html><body><img src="CID:Image%40Host"></body></html>', "html", "utf-8"))
img = MIMEImage(PNG, "png"); img.add_header("Content-ID", "<image@host>")
root.attach(img)
save("04d_cid_encoded", root)

# 04e Content-Location reference -------------------------------------------
root = MIMEMultipart("related"); hdr(root, "Content-Location")
root.attach(MIMEText('<html><body><img src="images/banner.png"></body></html>', "html", "utf-8"))
img = MIMEImage(PNG, "png"); img.add_header("Content-Location", "images/banner.png")
root.attach(img)
save("04e_content_location", root)

# 05 normal attachments (text body + pdf + txt + zip) -------------------
root = MIMEMultipart("mixed"); hdr(root, "Attachments")
root.attach(MIMEText("See attached", "plain", "utf-8"))
for fn, data, st in (("a.pdf", b"%PDF", "pdf"), ("notes.txt", b"hello", None), ("z.zip", b"PK\x03\x04", "zip")):
    if st:
        p = MIMEApplication(data, st)
    else:
        p = MIMEText(data.decode(), "plain", "utf-8")
    p.add_header("Content-Disposition", "attachment", filename=fn)
    root.attach(p)
save("05_attachments", root)

# 06a forwarded inline (Gmail style) -----------------------------------
m = EmailMessage(policy=SMTP); hdr(m, "Fwd: Original")
m.set_content("---------- Forwarded message ---------\nFrom: Carol <carol@example.net>\n\nOriginal body")
m.add_alternative('''<div dir="ltr"><div>FYI</div><br><div class="gmail_quote gmail_quote_container"><div dir="ltr" class="gmail_attr">---------- Forwarded message ---------<br>From: <strong class="gmail_sendername" dir="auto">Carol</strong> <span dir="auto">&lt;<a href="mailto:carol@example.net">carol@example.net</a>&gt;</span><br>Date: Sun, Dec 6, 2026<br>Subject: Original<br>To: &lt;alice@example.com&gt;<br></div><br><br><div dir="ltr">Original body</div>
</div></div>''', subtype="html")
save("06a_forward_inline", m)

# 06b forwarded as attachment (message/rfc822) --------------------------
inner = EmailMessage(policy=SMTP); hdr(inner, "Inner message"); inner.set_content("inner body")
root = MIMEMultipart("mixed"); hdr(root, "Fwd as attachment")
root.attach(MIMEText("Please see the forwarded message", "plain", "utf-8"))
from email.mime.message import MIMEMessage
mm = MIMEMessage(inner); mm.add_header("Content-Disposition", "attachment", filename="Inner message.eml")
root.attach(mm)
save("06b_forward_attached", root)

# 07 nested quoted replies (Gmail + Apple + Outlook idioms) -------------
m = EmailMessage(policy=SMTP); hdr(m, "Re: Re: Re: thread")
m.set_content("reply 3\n\n> reply 2\n> > reply 1\n> > > original\n")
m.add_alternative('''<div dir="ltr">reply 3<br><br><div class="gmail_quote"><div dir="ltr" class="gmail_attr">On Sun, B wrote:<br></div><blockquote class="gmail_quote" style="margin:0px 0px 0px 0.8ex;border-left:1px solid rgb(204,204,204);padding-left:1ex">reply 2<br><div class="gmail_quote"><blockquote class="gmail_quote" style="margin:0px 0px 0px 0.8ex;border-left:1px solid rgb(204,204,204);padding-left:1ex">reply 1<blockquote type="cite">original (apple style, no inline style)</blockquote></blockquote></div></blockquote></div></div>''', subtype="html")
save("07_nested_quotes", m)

# 08 complex nested tables, media queries, bgcolor ----------------------
html = '''<!DOCTYPE html PUBLIC "-//W3C//DTD XHTML 1.0 Transitional//EN" "http://www.w3.org/TR/xhtml1/DTD/xhtml1-transitional.dtd">
<html xmlns="http://www.w3.org/1999/xhtml" lang="en"><head>
<meta http-equiv="Content-Type" content="text/html; charset=UTF-8"><meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>Newsletter</title>
<!--[if mso]><style>td{font-family:Arial}</style><![endif]-->
<style type="text/css">
body{margin:0;padding:0;background-color:#f4f4f4}
@media only screen and (max-width:480px){.container{width:100%!important}.stack{display:block!important;width:100%!important}}
.btn a{background:#0b57d0;color:#fff;padding:10px 18px;text-decoration:none}
</style></head>
<body bgcolor="#f4f4f4" style="margin:0;padding:0">
<table role="presentation" width="100%" cellpadding="0" cellspacing="0" border="0" bgcolor="#f4f4f4"><tr><td align="center">
<table class="container" width="600" cellpadding="0" cellspacing="0" style="width:600px;background:#ffffff">
<tr><td style="padding:20px 24px;font:16px/24px Arial,sans-serif;color:#222">
<table width="100%"><tr><td class="stack" width="50%" valign="top"><img src="https://img.example.com/a.jpg" width="276" height="150" style="display:block" alt="A"></td>
<td class="stack" width="50%" valign="top"><table><tr><td><h2 style="margin:0">Title</h2></td></tr><tr><td class="btn"><a href="https://example.com/go?x=1&amp;y=2" target="_blank">Read more</a></td></tr></table></td></tr></table>
</td></tr></table></td></tr></table>
<img src="https://track.example.com/open.gif?id=42" width="1" height="1" style="display:none">
</body></html>'''
m = EmailMessage(policy=SMTP); hdr(m, "Complex tables")
m.set_content("Newsletter plain")
m.add_alternative(html, subtype="html")
save("08_complex_tables", m)

# 09 remote content variety ---------------------------------------------
html = '''<html><head><link rel="stylesheet" href="http://fonts.example.com/f.css"><style>@import url("https://evil.example/x.css");.hero{background-image:url('http://cdn.example.com/bg.png')}@font-face{font-family:X;src:url(//cdn.example.com/x.woff2)}</style></head>
<body background="http://cdn.example.com/body.gif"><div class="hero" style="background:url(https://cdn.example.com/h.jpg) no-repeat">Hi</div>
<img src="http://a.example.com/1.png" srcset="https://a.example.com/2x.png 2x" width="100" height="50" alt="One">
<img src="//b.example.com/2.png" alt="Two"><img src="data:image/png;base64,AAAA" alt="Inline data">
<picture><source srcset="https://c.example.com/x.webp"><img src="https://c.example.com/x.png"></picture></body></html>'''
m = EmailMessage(policy=SMTP); hdr(m, "Remote content")
m.set_content(html, subtype="html")
save("09_remote", m)

# 10a Bangla UTF-8 base64 html ------------------------------------------
m = EmailMessage(policy=SMTP); hdr(m, "বাংলা বিষয়")
m.set_content("আপনাকে স্বাগতম! এটি একটি পরীক্ষা।", cte="base64")
m.add_alternative("<html><body><p>আপনাকে স্বাগতম! এটি একটি <b>পরীক্ষা</b>।</p><p>日本語 · العربية · Ελληνικά · emoji 🎉</p></body></html>", subtype="html", cte="quoted-printable")
save("10a_bangla_utf8", m)

# 10b raw 8-bit UTF-8 mislabelled us-ascii (hand written) -----------------
raw = ("From: a@example.com\r\nTo: b@example.org\r\nSubject: mislabelled\r\nMIME-Version: 1.0\r\n"
       "Content-Type: text/plain; charset=us-ascii\r\nContent-Transfer-Encoding: 8bit\r\n\r\n"
       "আমার সোনার বাংলা\r\n").encode("utf-8")
open(os.path.join(OUT, "10b_bangla_mislabelled_ascii.eml"), "wb").write(raw)

# 10c unknown charset name + windows-1252 content --------------------------
raw = ("From: a@example.com\r\nTo: b@example.org\r\nSubject: weird charset\r\nMIME-Version: 1.0\r\n"
       "Content-Type: text/html; charset=x-unknown-charset\r\nContent-Transfer-Encoding: 8bit\r\n\r\n").encode("ascii") \
      + "<html><body>Caf\u00e9 \u201cquoted\u201d \u20ac5</body></html>".encode("cp1252")
open(os.path.join(OUT, "10c_unknown_charset.eml"), "wb").write(raw)

# 10d html without header charset but with <meta charset> (windows-1252) ---------
raw = ("From: a@example.com\r\nTo: b@example.org\r\nSubject: meta charset\r\nMIME-Version: 1.0\r\n"
       "Content-Type: text/html\r\nContent-Transfer-Encoding: 8bit\r\n\r\n").encode("ascii") \
      + "<html><head><meta charset=\"windows-1252\"></head><body>Na\u00efve caf\u00e9</body></html>".encode("cp1252")
open(os.path.join(OUT, "10d_meta_charset.eml"), "wb").write(raw)

# 11 Apple Mail style mixed: text, image, text ------------------------------
root = MIMEMultipart("mixed"); hdr(root, "Apple mixed layout")
root.attach(MIMEText('<html><head><meta http-equiv="Content-Type" content="text/html; charset=us-ascii"></head><body style="word-wrap:break-word"><div>First paragraph</div><div><br></div></body></html>', "html", "us-ascii"))
img = MIMEImage(PNG, "png"); img.add_header("Content-Disposition", "inline", filename="IMG_0001.png"); img.add_header("Content-ID", "<apple-img-1>")
root.attach(img)
root.attach(MIMEText('<html><head><meta http-equiv="Content-Type" content="text/html; charset=us-ascii"></head><body style="word-wrap:break-word"><div>Second paragraph</div></body></html>', "html", "us-ascii"))
save("11_apple_mixed", root)

# 12 hostile html -------------------------------------------------------
html = '''<html><head><base href="http://evil.example/"><meta http-equiv="refresh" content="0;url=http://evil.example"><script>alert(1)</script></head>
<body onload="alert(2)"><a href="javascript:alert(3)" onclick="alert(4)">x</a><a href="  JaVa&#x73;cript:alert(5)">y</a>
<a href="https://ok.example/p?a=1&amp;b=2" target="_blank">ok</a><a href="mailto:me@example.com">mail</a><a href="tel:+8801700000000">tel</a>
<iframe src="http://evil.example/frame"></iframe><object data="x.swf"></object><embed src="x.swf">
<form action="http://evil.example/post"><input name="q" value="v"><button formaction="http://evil.example/2">go</button></form>
<img src="x" onerror="alert(6)"><svg onload="alert(7)"><script>alert(8)</script></svg>
<div style="background:url(javascript:alert(9))">z</div><a href="file:///etc/passwd">f</a><a href="intent://x#Intent;end">i</a>
<noscript><img src="http://track.example/ns.gif"></noscript></body></html>'''
m = EmailMessage(policy=SMTP); hdr(m, "Hostile")
m.set_content(html, subtype="html")
save("12_hostile", m)

# 13 several text parts in mixed (mailing-list footer) ----------------------
root = MIMEMultipart("mixed"); hdr(root, "List footer")
root.attach(MIMEText("Main body text", "plain", "utf-8"))
root.attach(MIMEText("-- \nList footer text", "plain", "utf-8"))
save("13_list_footer", root)

# 14 html-only body with hidden preheader + style leak check ----------------
m = EmailMessage(policy=SMTP); hdr(m, "Preheader")
m.set_content('<html><head><style>.x{color:red}</style><title>T</title></head><body><div style="display:none;max-height:0">PREHEADER SECRET</div><p>Visible &amp; <a href="https://e.example">link</a></p><ul><li>One</li><li>Two</li></ul><table><tr><td>A</td><td>B</td></tr></table></body></html>', subtype="html")
save("14_preheader", m)
print("fixtures written:", len(os.listdir(OUT)))
