package app.imapmail.data

import java.io.File
import java.util.Date
import javax.activation.DataHandler
import javax.activation.FileDataSource
import javax.mail.Message
import javax.mail.Part
import javax.mail.Session
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeBodyPart
import javax.mail.internet.MimeMessage
import javax.mail.internet.MimeMultipart
import javax.mail.internet.MimeUtility

/** A FileDataSource that reports the content type we detected instead of guessing. */
private class TypedFileDataSource(file: File, private val type: String) : FileDataSource(file) {
    override fun getContentType(): String = type
}

/** MimeMessage that keeps a Message-ID we chose, so a stored draft can be found and replaced later. */
private class IdMimeMessage(session: Session, private val fixedId: String?) : MimeMessage(session) {
    override fun updateMessageID() {
        if (fixedId != null) setHeader("Message-ID", fixedId) else super.updateMessageID()
    }
}

object MessageBuilder {

    fun newMessageId(email: String): String {
        val domain = email.substringAfter('@', "localhost")
        return "<${java.util.UUID.randomUUID()}@$domain>"
    }

    fun build(session: Session, m: OutgoingMessage): MimeMessage {
        val msg = IdMimeMessage(session, m.messageId)
        msg.setFrom(InternetAddress(m.fromEmail))
        if (m.to.isNotBlank()) msg.setRecipients(Message.RecipientType.TO, InternetAddress.parse(m.to, false))
        if (m.cc.isNotBlank()) msg.setRecipients(Message.RecipientType.CC, InternetAddress.parse(m.cc, false))
        if (m.bcc.isNotBlank()) msg.setRecipients(Message.RecipientType.BCC, InternetAddress.parse(m.bcc, false))
        msg.setSubject(m.subject, "UTF-8")
        msg.sentDate = Date()
        m.inReplyTo?.let { msg.setHeader("In-Reply-To", it) }
        m.references?.takeIf { it.isNotBlank() }?.let { msg.setHeader("References", it) }

        // Formatting markers (**bold**, __italic__, [links](url)) make this a plain + HTML message; without any,
        // it goes out as plain text, byte for byte as before.
        val rich = RichText.hasFormatting(m.body)
        val plainBody = if (rich) RichText.toPlain(m.body) else m.body

        fun bodyPart(): MimeBodyPart {
            val part = MimeBodyPart()
            if (!rich) {
                part.setText(plainBody, "UTF-8")
            } else {
                val plain = MimeBodyPart().apply { setText(plainBody, "UTF-8") }
                val html = MimeBodyPart().apply { setContent(RichText.toHtml(m.body), "text/html; charset=UTF-8") }
                // Plain first, HTML last: mail apps show the last alternative they understand.
                part.setContent(MimeMultipart("alternative").apply { addBodyPart(plain); addBodyPart(html) })
            }
            return part
        }

        if (m.attachments.isEmpty()) {
            if (rich) {
                msg.setContent(MimeMultipart("alternative").apply {
                    addBodyPart(MimeBodyPart().apply { setText(plainBody, "UTF-8") })
                    addBodyPart(MimeBodyPart().apply { setContent(RichText.toHtml(m.body), "text/html; charset=UTF-8") })
                })
            } else {
                msg.setText(m.body, "UTF-8")
            }
        } else {
            val multipart = MimeMultipart("mixed")
            multipart.addBodyPart(bodyPart())
            for (a in m.attachments) {
                val part = MimeBodyPart()
                part.dataHandler = DataHandler(TypedFileDataSource(File(a.path), a.mime))
                part.fileName = MimeUtility.encodeText(a.name, "UTF-8", null)
                part.disposition = Part.ATTACHMENT
                multipart.addBodyPart(part)
            }
            msg.setContent(multipart)
        }
        msg.saveChanges()
        return msg
    }
}
