package app.imapmail.data

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import javax.mail.Multipart
import javax.mail.Part
import javax.mail.internet.ContentType
import javax.mail.internet.MimeUtility

/**
 * MIME interpretation for display. Depends only on javax.mail so it runs on a plain JVM in tests.
 *
 * What it decides:
 *  - Which text/html and text/plain parts form the message body (alternative / related / mixed).
 *  - Which parts are real attachments. [attachmentParts] keeps the exact enumeration order the app
 *    has always used, because cached messages store attachment indexes and [MailRepository] later
 *    streams "attachment N" by walking the tree again.
 *  - Which parts are inline resources (Content-ID / Content-Location) that the HTML can reference.
 */
object MailParser {

    private const val MAX_DEPTH = 16
    private const val MAX_RESOURCE_BYTES = 8L * 1024 * 1024
    private const val MAX_TOTAL_RESOURCE_BYTES = 24L * 1024 * 1024
    private const val MAX_POSITIONAL_IMAGES = 20
    const val DEFAULT_CACHE_BYTES = 64L * 1024 * 1024

    class Body(val html: String?, val text: String?)

    class ResourcePart(
        /** Normalised Content-ID, or a synthetic "att-N" key for positional images. */
        val key: String,
        val location: String?,
        val mime: String,
        val part: Part,
    )

    class Parsed(
        val html: String?,
        val text: String?,
        /** Parts that carry a Content-ID / Content-Location anywhere in the message. */
        val resources: List<ResourcePart>,
    )

    // ------------------------------------------------------------------ small helpers

    fun mimeOf(part: Part): String =
        runCatching { part.contentType.substringBefore(';').trim().lowercase() }
            .getOrDefault("application/octet-stream")

    private fun isMime(part: Part, pattern: String): Boolean =
        runCatching { part.isMimeType(pattern) }.getOrDefault(false)

    private fun disposition(part: Part): String? = runCatching { part.disposition }.getOrNull()

    private fun fileNameOf(part: Part): String? = runCatching { part.fileName }.getOrNull()

    fun contentId(part: Part): String? =
        runCatching { part.getHeader("Content-ID")?.firstOrNull() }.getOrNull()
            ?.let { HtmlIds.norm(it) }?.takeIf { it.isNotEmpty() }

    private fun contentLocation(part: Part): String? =
        runCatching { part.getHeader("Content-Location")?.firstOrNull() }.getOrNull()
            ?.trim()?.takeIf { it.isNotEmpty() }

    fun isInlineDisposition(part: Part): Boolean = Part.INLINE.equals(disposition(part), ignoreCase = true)

    private fun multipartOf(part: Part): Multipart? =
        runCatching { part.content as? Multipart }.getOrNull()

    private fun children(mp: Multipart): List<Part> =
        (0 until mp.count).mapNotNull { runCatching { mp.getBodyPart(it) }.getOrNull() }

    // ------------------------------------------------------------------ attachments (order is a contract)

    /** True for the parts the app lists as attachments (the historical rule; do not change lightly). */
    private fun isAttachmentLeaf(part: Part): Boolean {
        if (isMime(part, "message/rfc822")) return true
        return Part.ATTACHMENT.equals(disposition(part), ignoreCase = true) || !fileNameOf(part).isNullOrBlank()
    }

    /** Attachment parts in stable depth-first order. Index N here is "attachment N" everywhere. */
    fun attachmentParts(root: Part): List<Part> {
        val out = ArrayList<Part>()
        fun walk(p: Part) {
            when {
                isMime(p, "multipart/*") -> multipartOf(p)?.let { mp -> children(mp).forEach { walk(it) } }
                isAttachmentLeaf(p) -> out += p
            }
        }
        walk(root)
        return out
    }

    // ------------------------------------------------------------------ charset-aware text reading

    private fun charsetOrNull(name: String?): Charset? {
        if (name.isNullOrBlank()) return null
        return runCatching { Charset.forName(MimeUtility.javaCharset(name.trim().trim('"'))) }.getOrNull()
    }

    private val META_CHARSET = Regex("""<meta[^>]+charset\s*=\s*["']?\s*([A-Za-z0-9_\-:.]+)""", RegexOption.IGNORE_CASE)

    private fun decodeStrictUtf8(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    } catch (e: CharacterCodingException) {
        null
    }

    /**
     * Decodes a text part. We read the transfer-decoded bytes ourselves instead of trusting
     * Part.getContent(): that call throws for unknown charsets, and turns 8-bit UTF-8 text that is
     * (wrongly) labelled us-ascii into question marks. Bangla mail hits both problems regularly.
     */
    private val ASCII_LABELS = setOf("us-ascii", "ascii", "us", "ansi_x3.4-1968", "iso646-us", "iso_646.irv:1991", "cp367")

    internal fun decodeText(bytes: ByteArray, declared: String?, isHtml: Boolean): String {
        val label = declared?.trim()?.trim('"')?.lowercase()
        // NB: check the label itself. MimeUtility.javaCharset("us-ascii") returns ISO-8859-1, which
        // would silently turn UTF-8 bytes into mojibake.
        val ascii = label.isNullOrEmpty() || label in ASCII_LABELS
        val declaredCs = if (ascii) null else charsetOrNull(declared)
        val text: String = when {
            // Valid UTF-8 beats a missing/ascii label, and is almost never a coincidence otherwise.
            declaredCs == null -> decodeStrictUtf8(bytes) ?: run {
                val sniffed = if (isHtml) charsetOrNull(
                    META_CHARSET.find(String(bytes, 0, minOf(bytes.size, 4096), Charsets.ISO_8859_1))?.groupValues?.get(1)
                ) else null
                String(bytes, sniffed ?: charsetOrNull("windows-1252") ?: Charsets.ISO_8859_1)
            }
            else -> String(bytes, declaredCs)
        }
        return text.removePrefix("\uFEFF")
    }

    private fun readText(part: Part, isHtml: Boolean): String? {
        val bytes = runCatching { part.inputStream.use { it.readBytes() } }.getOrNull() ?: return null
        val declared = runCatching { ContentType(part.contentType).getParameter("charset") }.getOrNull()
        return decodeText(bytes, declared, isHtml)
    }

    // ------------------------------------------------------------------ body selection

    private class Ctx {
        var syntheticCounter = 0
        val resources = ArrayList<ResourcePart>()
    }

    private fun extract(part: Part, depth: Int, ctx: Ctx): Body? {
        if (depth > MAX_DEPTH) return null
        if (isMime(part, "multipart/*")) {
            val mp = multipartOf(part) ?: return null
            val kids = children(mp)
            val sub = mimeOf(part).substringAfter('/')
            return when (sub) {
                "alternative" -> alternative(kids, depth, ctx)
                "related" -> related(part, kids, depth, ctx)
                else -> mixed(kids, depth, ctx)
            }
        }
        if (isAttachmentLeaf(part)) return null
        return when {
            isMime(part, "text/html") -> readText(part, true)?.let { Body(it, null) }
            isMime(part, "text/plain") -> readText(part, false)?.let { Body(null, it) }
            else -> null
        }
    }

    /** The richest alternative wins: last usable html, plus the plain-text sibling for the text view. */
    private fun alternative(kids: List<Part>, depth: Int, ctx: Ctx): Body? {
        val bodies = kids.mapNotNull { extract(it, depth + 1, ctx) }
        val html = bodies.lastOrNull { !it.html.isNullOrBlank() }?.html
        val text = bodies.lastOrNull { !it.text.isNullOrBlank() }?.text
        if (html == null && text == null) return null
        return Body(html, text)
    }

    /** The root (the `start` part, else the first body-bearing child) is the document; others are resources. */
    private fun related(part: Part, kids: List<Part>, depth: Int, ctx: Ctx): Body? {
        val start = runCatching { ContentType(part.contentType).getParameter("start") }.getOrNull()
            ?.let { HtmlIds.norm(it) }
        val ordered = if (start != null) {
            kids.sortedBy { if (contentId(it) == start) 0 else 1 }
        } else {
            kids
        }
        for (k in ordered) extract(k, depth + 1, ctx)?.let { return it }
        return null
    }

    /**
     * Mixed content: every inline text part is shown in order (mailing-list footers, Apple Mail's
     * text/image/text layout). Inline images that the HTML does not reference by cid are placed
     * where they appear.
     */
    private fun mixed(kids: List<Part>, depth: Int, ctx: Ctx): Body? {
        class Item(val body: Body?, val image: Part?)

        val items = ArrayList<Item>()
        for (k in kids) {
            if (!isMime(k, "multipart/*") && isAttachmentLeaf(k)) {
                val mime = mimeOf(k)
                if (isInlineDisposition(k) && mime in POSITIONAL_IMAGE_TYPES && !isMime(k, "message/rfc822")) {
                    items += Item(null, k)
                }
                continue
            }
            extract(k, depth + 1, ctx)?.let { items += Item(it, null) }
        }
        if (items.isEmpty()) return null

        val referenced = HashSet<String>()
        items.forEach { it.body?.html?.let { h -> referenced += MailHtml.referencedCids(h) } }

        val htmlParts = ArrayList<String>()
        val textParts = ArrayList<String>()
        var anyHtml = false
        var positional = 0
        // First pass: is there any HTML at all? Then plain text parts must be converted to HTML too.
        for (item in items) if (!item.body?.html.isNullOrBlank()) anyHtml = true
        val hasPlacedImage = items.any { item ->
            val img = item.image
            img != null && (contentId(img) ?: "") !in referenced
        }
        if (hasPlacedImage) anyHtml = true

        for (item in items) {
            val b = item.body
            val img = item.image
            if (b != null) {
                val h = b.html
                val t = b.text
                if (!h.isNullOrBlank()) htmlParts += h else if (!t.isNullOrBlank()) htmlParts += MailHtml.textToHtml(t)
                if (!t.isNullOrBlank()) textParts += t
                else if (!h.isNullOrBlank()) textParts += MailHtml.toPlainText(h)
            } else if (img != null) {
                val cid = contentId(img)
                if (cid != null && cid in referenced) continue // rendered through the HTML's own reference
                if (positional >= MAX_POSITIONAL_IMAGES) continue
                positional++
                val key = "att-${ctx.syntheticCounter++}"
                ctx.resources += ResourcePart(key, null, mimeOf(img), img)
                htmlParts += "<div><img src=\"cid:$key\" style=\"max-width:100%\"></div>"
            }
        }
        val text = textParts.filter { it.isNotBlank() }.joinToString("\n\n").ifBlank { null }
        val html = if (anyHtml && htmlParts.isNotEmpty()) MailHtml.mergeDocuments(htmlParts) else null
        return Body(html, text)
    }

    private val POSITIONAL_IMAGE_TYPES = setOf(
        "image/png", "image/jpeg", "image/jpg", "image/pjpeg", "image/gif", "image/webp", "image/bmp",
    )

    /** Every part (outside nested messages) that can be referenced from HTML. */
    private fun collectResources(root: Part, ctx: Ctx) {
        fun walk(p: Part, depth: Int) {
            if (depth > MAX_DEPTH) return
            if (isMime(p, "multipart/*")) {
                multipartOf(p)?.let { mp -> children(mp).forEach { walk(it, depth + 1) } }
                return
            }
            if (isMime(p, "message/rfc822") || isMime(p, "text/*")) return
            val cid = contentId(p)
            val loc = contentLocation(p)
            if (cid != null || loc != null) {
                ctx.resources += ResourcePart(cid ?: "loc:${loc!!.lowercase()}", loc, mimeOf(p), p)
            }
        }
        walk(root, 0)
    }

    fun parse(root: Part): Parsed {
        val ctx = Ctx()
        val body = extract(root, 0, ctx)
        collectResources(root, ctx)
        return Parsed(
            html = body?.html?.takeIf { it.isNotBlank() },
            text = body?.text?.takeIf { it.isNotBlank() },
            resources = ctx.resources,
        )
    }

    // ------------------------------------------------------------------ materialising inline images

    private fun sniffMime(head: ByteArray, declared: String): String = when {
        head.size >= 8 && head[0] == 0x89.toByte() && head[1] == 'P'.code.toByte() -> "image/png"
        head.size >= 3 && head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte() -> "image/jpeg"
        head.size >= 6 && String(head, 0, 4, Charsets.ISO_8859_1) == "GIF8" -> "image/gif"
        head.size >= 12 && String(head, 0, 4, Charsets.ISO_8859_1) == "RIFF" &&
            String(head, 8, 4, Charsets.ISO_8859_1) == "WEBP" -> "image/webp"
        head.size >= 2 && head[0] == 'B'.code.toByte() && head[1] == 'M'.code.toByte() -> "image/bmp"
        else -> declared
    }

    private fun looksLikeImageMime(m: String) = m.startsWith("image/")

    /**
     * Writes the resources that [html] actually refers to into [dir] and returns their descriptions.
     * Only referenced resources are fetched, so unrelated attachments are never downloaded here.
     * [relativeBase] is prepended to the stored file name so callers can keep paths relative.
     */
    fun materialize(parsed: Parsed, html: String?, dir: File, relativeBase: String): List<InlineResource> {
        if (html.isNullOrBlank() || parsed.resources.isEmpty()) return emptyList()
        val cids = MailHtml.referencedCids(html)
        val lowerHtml = html.lowercase()
        val wanted = parsed.resources.filter { r ->
            r.key in cids || r.key.startsWith("att-") ||
                (r.location != null && lowerHtml.contains(r.location.lowercase()))
        }
        if (wanted.isEmpty()) return emptyList()
        dir.mkdirs()
        val out = ArrayList<InlineResource>()
        var total = 0L
        val seen = HashSet<String>()
        for ((n, r) in wanted.withIndex()) {
            if (!seen.add(r.key + "|" + (r.location ?: ""))) continue
            val bytes = runCatching { r.part.inputStream.use { it.readNBytesCapped(MAX_RESOURCE_BYTES) } }.getOrNull()
                ?: continue
            if (total + bytes.size > MAX_TOTAL_RESOURCE_BYTES) continue
            val mime = sniffMime(bytes, r.mime)
            if (!looksLikeImageMime(mime) && !mime.startsWith("font/") && mime != "text/css") continue
            val name = "$n"
            runCatching { File(dir, name).writeBytes(bytes) }.getOrNull() ?: continue
            total += bytes.size
            out += InlineResource(
                cid = if (r.key.startsWith("loc:")) "" else r.key,
                mime = mime,
                file = "$relativeBase/$name",
                size = bytes.size,
                location = r.location,
            )
        }
        return out
    }

    /** Reads at most [cap] bytes; returns null when the stream is larger (so it is skipped, not truncated). */
    private fun java.io.InputStream.readNBytesCapped(cap: Long): ByteArray? {
        val buf = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val r = read(chunk)
            if (r < 0) break
            total += r
            if (total > cap) return null
            buf.write(chunk, 0, r)
        }
        return buf.toByteArray()
    }

    /** Deletes the least recently modified message folders until the cache fits in [maxBytes]. */
    fun trimCache(root: File, maxBytes: Long = DEFAULT_CACHE_BYTES) {
        val dirs = root.listFiles()?.filter { it.isDirectory } ?: return
        fun size(d: File) = d.listFiles()?.sumOf { it.length() } ?: 0L
        var total = dirs.sumOf { size(it) }
        for (d in dirs.sortedBy { it.lastModified() }) {
            if (total <= maxBytes) break
            total -= size(d)
            d.listFiles()?.forEach { it.delete() }
            d.delete()
        }
    }

    /** A filesystem-safe, stable folder name for one message. */
    fun cacheKey(accountId: String, folder: String, uid: Long): String {
        val md = java.security.MessageDigest.getInstance("SHA-1")
            .digest("$accountId|$folder|$uid".toByteArray(Charsets.UTF_8))
        return md.joinToString("") { "%02x".format(it) }.take(24)
    }

    /** Tiny indirection so the parser does not need to reference MailHtml's normaliser everywhere. */
    private object HtmlIds {
        fun norm(s: String) = MailHtml.normCid(s)
    }
}
