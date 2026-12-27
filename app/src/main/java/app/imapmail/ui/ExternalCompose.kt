package app.imapmail.ui

import android.content.Intent
import android.net.MailTo
import android.net.Uri
import android.os.Bundle
import androidx.core.os.BundleCompat

/** A message started from outside the app: tapping a mailto: link, or sharing text or files to the app. */
data class ExternalCompose(
    val to: String = "",
    val cc: String = "",
    val bcc: String = "",
    val subject: String = "",
    val body: String = "",
    val uris: List<Uri> = emptyList(),
)

/** Reads a mailto: link or a Share-menu intent. Returns null for any other intent. */
fun parseExternalCompose(intent: Intent?): ExternalCompose? {
    intent ?: return null
    val extras = intent.extras ?: Bundle.EMPTY
    fun list(key: String) = intent.getStringArrayExtra(key)?.filter { it.isNotBlank() }?.joinToString(", ").orEmpty()
    val extraSubject = intent.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty()
    val extraText = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()

    return when (intent.action) {
        Intent.ACTION_SENDTO, Intent.ACTION_VIEW -> {
            val data = intent.data ?: return null
            if (!"mailto".equals(data.scheme, ignoreCase = true)) return null
            val mt = runCatching { MailTo.parse(data.toString()) }.getOrNull() ?: return null
            ExternalCompose(
                to = listOf(mt.to.orEmpty(), list(Intent.EXTRA_EMAIL)).filter { it.isNotBlank() }.joinToString(", "),
                cc = listOf(mt.cc.orEmpty(), list(Intent.EXTRA_CC)).filter { it.isNotBlank() }.joinToString(", "),
                bcc = listOf(mt.headers?.get("bcc").orEmpty(), list(Intent.EXTRA_BCC)).filter { it.isNotBlank() }.joinToString(", "),
                subject = mt.subject ?: extraSubject,
                body = mt.body ?: extraText,
            )
        }
        Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> {
            val streams = buildList {
                BundleCompat.getParcelable(extras, Intent.EXTRA_STREAM, Uri::class.java)?.let { add(it) }
                BundleCompat.getParcelableArrayList(extras, Intent.EXTRA_STREAM, Uri::class.java)?.let { addAll(it) }
                intent.clipData?.let { clip ->
                    for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { add(it) }
                }
            }.distinct()
            ExternalCompose(
                to = list(Intent.EXTRA_EMAIL),
                cc = list(Intent.EXTRA_CC),
                bcc = list(Intent.EXTRA_BCC),
                subject = extraSubject,
                body = extraText,
                uris = streams,
            )
        }
        else -> null
    }
}
