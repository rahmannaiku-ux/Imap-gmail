package app.imapmail.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.LruCache
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL

/**
 * Decodes the images in a message for the native renderer. No WebView involved.
 *  - cid: / Content-Location images come from files the repository saved in the app cache,
 *  - data: images are decoded in place,
 *  - remote images are fetched over https only, and only when the caller says the user allowed it.
 * Bitmaps are down-sampled to the width they will be drawn at, and cached in a size-bounded LRU.
 */
object MailImages {
    private const val MAX_BYTES = 8 * 1024 * 1024
    private const val MAX_DATA_URI_CHARS = 12 * 1024 * 1024

    private val cache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    fun isRemote(src: String): Boolean {
        val s = src.trim().lowercase()
        return s.startsWith("http:") || s.startsWith("https:") || s.startsWith("//")
    }

    /**
     * Loads [src]. [local] maps cid:/relative references to a file on disk.
     * Returns null when the image is unavailable (or remote and not [allowRemote]); never throws.
     */
    fun load(src: String, reqWidth: Int, local: (String) -> File?, allowRemote: Boolean): Bitmap? = try {
        val s = src.trim()
        val lower = s.lowercase()
        when {
            lower.startsWith("data:image/") -> cached("d:${s.hashCode()}:${s.length}:$reqWidth") { decode(dataBytes(s), reqWidth) }
            isRemote(s) -> if (!allowRemote) null else {
                val url = httpsUrl(s)
                cached("r:$url:$reqWidth") { download(url)?.let { decode(it, reqWidth) } }
            }
            else -> local(s)?.takeIf { it.isFile }?.let { f ->
                cached("f:${f.path}:${f.lastModified()}:$reqWidth") { decode(f.readBytes(), reqWidth) }
            }
        }
    } catch (e: Throwable) {
        null // includes OutOfMemoryError: a broken image must never take the message down
    }

    private inline fun cached(key: String, produce: () -> Bitmap?): Bitmap? {
        cache.get(key)?.let { return it }
        val b = produce() ?: return null
        cache.put(key, b)
        return b
    }

    private fun dataBytes(uri: String): ByteArray? {
        if (uri.length > MAX_DATA_URI_CHARS) return null
        val comma = uri.indexOf(',')
        if (comma < 0 || !uri.substring(0, comma).contains(";base64", ignoreCase = true)) return null
        return Base64.decode(uri.substring(comma + 1).trim(), Base64.DEFAULT)
    }

    fun decode(bytes: ByteArray?, reqWidth: Int): Bitmap? {
        if (bytes == null || bytes.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        // Never decode far more pixels than will be shown; also bound very tall images.
        while (bounds.outWidth / (sample * 2) >= reqWidth || (bounds.outHeight / (sample * 2)).toLong() * (bounds.outWidth / (sample * 2)) > 12_000_000L) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    /** http and protocol-relative URLs are upgraded to https (cleartext is blocked on current Android). */
    private fun httpsUrl(s: String): String = when {
        s.startsWith("//") -> "https:$s"
        s.startsWith("http:", ignoreCase = true) -> "https:" + s.substring(5)
        else -> s
    }

    /** A message must not be able to make the phone talk to devices on its own network. */
    private fun isPrivateHost(host: String): Boolean {
        val h = host.lowercase()
        if (h == "localhost" || h.endsWith(".local") || h.endsWith(".internal") || h.endsWith(".invalid")) return true
        return try {
            val a = InetAddress.getByName(host)
            a.isAnyLocalAddress || a.isLoopbackAddress || a.isLinkLocalAddress || a.isSiteLocalAddress || a.isMulticastAddress
        } catch (e: Exception) {
            true
        }
    }

    private fun download(url: String): ByteArray? {
        val u = URL(url)
        if (u.protocol != "https" || isPrivateHost(u.host)) return null
        val c = u.openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 8_000
            c.readTimeout = 10_000
            c.instanceFollowRedirects = true
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) ImapMail")
            c.setRequestProperty("Accept", "image/*")
            if (c.responseCode != 200) return null
            if (c.contentLengthLong > MAX_BYTES) return null
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            c.inputStream.use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_BYTES) return null
                }
            }
            return out.toByteArray()
        } finally {
            c.disconnect()
        }
    }
}
