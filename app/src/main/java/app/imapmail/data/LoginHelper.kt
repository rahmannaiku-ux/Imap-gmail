package app.imapmail.data

import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.mail.AuthenticationFailedException
import javax.net.ssl.SSLException

/**
 * Sign-in helpers. Pure JVM so they can be tested against a fake IMAP server.
 *
 * Why this exists: a refused login used to be reported as a fixed "check your password" sentence,
 * hiding the server's real reason, and pasted passwords were sent with any invisible whitespace.
 */
object LoginHelper {

    private const val INVISIBLE = "\u200B\u200C\u200D\u2060\uFEFF\u00A0"

    /** Removes leading/trailing whitespace and zero-width characters, which pasting often adds. */
    fun cleanPassword(p: String): String = p.trim { it.isWhitespace() || it in INVISIBLE }

    /** The password as typed first, then (only if different) the cleaned version. */
    fun passwordCandidates(p: String): List<String> = listOf(p, cleanPassword(p)).distinct().filter { it.isNotEmpty() }

    /** True when a server's refusal text clearly says it is rate limiting or blocking us, not that the password is wrong.
     *  (Vaguer wordings such as "try again" or "temporary failure" are not treated as a block: they only change the hint.) */
    fun looksBlocked(reason: String?): Boolean {
        val lower = reason?.lowercase().orEmpty()
        return listOf("too many", "blocked", "banned", "rate limit", "rate-limit", "throttl", "lockout", "locked out")
            .any { lower.contains(it) }
    }

    /** How long the sign-in button stays disabled after the server says it is blocking us. */
    const val BLOCK_COOLDOWN_MS = 5 * 60 * 1000L

    /**
     * Runs [attempt] with each candidate password until one works. Only an ordinary authentication refusal
     * moves on to the next candidate; any other error (network, TLS) is thrown immediately, and so is a
     * refusal that says the server is blocking or rate limiting us (another try would only extend the block).
     * Returns the password that worked together with the result.
     */
    suspend fun <T> firstWorking(password: String, attempt: suspend (String) -> T): Pair<String, T> {
        var last: AuthenticationFailedException? = null
        for (candidate in passwordCandidates(password)) {
            try {
                return candidate to attempt(candidate)
            } catch (e: AuthenticationFailedException) {
                if (looksBlocked(serverReason(e))) throw e
                last = e
            }
        }
        throw last ?: AuthenticationFailedException("Empty password")
    }

    private fun causes(e: Throwable): Sequence<Throwable> = generateSequence(e) { it.cause }

    /** The server's own wording, without JavaMail's wrapper noise. */
    fun serverReason(e: Throwable): String? =
        e.message?.lineSequence()?.firstOrNull()?.trim()?.trim('.', ' ')?.takeIf { it.isNotEmpty() }?.take(200)

    fun friendly(e: Throwable): String {
        val chain = causes(e).toList()
        if (chain.any { it is AuthenticationFailedException }) {
            val auth = chain.first { it is AuthenticationFailedException }
            val reason = serverReason(auth)
            val lower = reason?.lowercase().orEmpty()
            val hint = when {
                looksBlocked(reason) || lower.contains("temporar") || lower.contains("try again") ->
                    " The server may be temporarily blocking sign-ins; wait a few minutes before trying again."
                lower.contains("app") && lower.contains("password") ->
                    " This account needs an app-specific password."
                else -> " Check the email address (some servers want just the part before the @) and the password."
            }
            return if (reason != null) "The server refused the login: \"$reason\".$hint"
            else "The server refused the login.$hint"
        }
        if (chain.any { it is UnknownHostException }) {
            return "Can't reach the server. Check the host name and your connection."
        }
        if (chain.any { it is SSLException }) {
            return "Couldn't make a secure connection. Check the server name and that the port is the SSL one (usually 993 for IMAP, 465 for SMTP)."
        }
        if (chain.any { it is SocketTimeoutException } || chain.any { it is ConnectException }) {
            return "The server didn't answer. Check the host name and port, and your connection."
        }
        return e.message?.lineSequence()?.firstOrNull()?.take(200) ?: e.javaClass.simpleName
    }
}
