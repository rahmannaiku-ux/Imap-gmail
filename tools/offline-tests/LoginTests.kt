package app.imapmail.tests

import app.imapmail.data.LoginHelper
import kotlinx.coroutines.runBlocking
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.util.Properties
import javax.mail.AuthenticationFailedException
import javax.mail.Session

/** A tiny IMAP server: greets, answers CAPABILITY, and checks LOGIN against one exact user/password. */
class FakeImap(private val user: String, private val password: String?, private val refusal: String) : AutoCloseable {
    private val server = ServerSocket(0)
    val port get() = server.localPort
    @Volatile var loginAttempts = mutableListOf<String>()
    private val thread = Thread {
        try {
            while (!server.isClosed) {
                val s = server.accept()
                Thread {
                    try {
                        val out = s.getOutputStream().bufferedWriter(Charsets.ISO_8859_1)
                        val inp = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.ISO_8859_1))
                        fun send(t: String) { out.write(t + "\r\n"); out.flush() }
                        send("* OK IMAP4rev1 ready")
                        while (true) {
                            val line = inp.readLine() ?: break
                            val tag = line.substringBefore(' ')
                            val rest = line.substringAfter(' ')
                            when {
                                rest.startsWith("CAPABILITY", true) -> { send("* CAPABILITY IMAP4rev1"); send("$tag OK done") }
                                rest.startsWith("LOGIN", true) -> {
                                    loginAttempts.add(rest)
                                    // JavaMail sends safe values as bare atoms and others as quoted strings.
                                    val args = Regex("\"((?:[^\"\\\\]|\\\\.)*)\"|(\\S+)").findAll(rest.substringAfter(' '))
                                        .map { it.groupValues[1].ifEmpty { it.groupValues[2] } }.toList()
                                    if (args.size >= 2 && args[0] == user && args[1] == password) send("$tag OK [CAPABILITY IMAP4rev1] Logged in")
                                    else send("$tag NO $refusal")
                                }
                                rest.startsWith("LOGOUT", true) -> { send("* BYE"); send("$tag OK"); break }
                                else -> send("$tag OK")
                            }
                        }
                    } catch (_: Exception) {
                    } finally { s.close() }
                }.start()
            }
        } catch (_: Exception) {
        }
    }.also { it.isDaemon = true; it.start() }
    override fun close() = server.close()
}

fun connectTo(port: Int, user: String, pw: String) {
    val props = Properties().apply {
        put("mail.imap.host", "127.0.0.1"); put("mail.imap.port", port.toString())
        put("mail.imap.connectiontimeout", "3000"); put("mail.imap.timeout", "3000")
    }
    val store = Session.getInstance(props).getStore("imap")
    try { store.connect("127.0.0.1", port, user, pw) } finally { runCatching { store.close() } }
}

fun runLoginTests() {
    section("28. sign-in: real server reason + pasted-password cleanup")

    check("cleanPassword strips spaces, NBSP, zero-width and BOM at the ends only",
        LoginHelper.cleanPassword(" \u00A0ab c\u200B\uFEFF\t") == "ab c" && LoginHelper.cleanPassword("a b") == "a b")
    check("a password that is already clean has a single candidate", LoginHelper.passwordCandidates("Secret1") == listOf("Secret1"))
    check("typed version is tried first, cleaned second", LoginHelper.passwordCandidates("Secret1 ") == listOf("Secret1 ", "Secret1"))

    FakeImap("support@x.example", "Secret-123", "[AUTHENTICATIONFAILED] Authentication failed.").use { srv ->
        val e = runCatching { connectTo(srv.port, "support@x.example", "wrong") }.exceptionOrNull()
        check("JavaMail raises AuthenticationFailedException for a refused LOGIN", e is AuthenticationFailedException, { e.toString() })
        val msg = LoginHelper.friendly(e!!)
        println("     message shown to the user: $msg")
        check("the message quotes the SERVER's reason instead of a fixed sentence", msg.contains("AUTHENTICATIONFAILED") && msg.contains("Authentication failed"), { msg })
        check("it no longer claims every refusal is a wrong password", !msg.startsWith("Sign-in failed. Check your password"))
        check("it points at the username form too", msg.contains("before the @"))
    }

    FakeImap("u", "p", "[UNAVAILABLE] Too many login failures from your IP, try again later").use { srv ->
        val e = runCatching { connectTo(srv.port, "u", "bad") }.exceptionOrNull()!!
        check("lock-out style refusals get a 'wait a few minutes' hint, not 'wrong password'",
            LoginHelper.friendly(e).contains("temporarily blocking") && LoginHelper.friendly(e).contains("Too many login failures"), { LoginHelper.friendly(e) })
    }
    FakeImap("u", "p", "[ALERT] Application-specific password required").use { srv ->
        val e = runCatching { connectTo(srv.port, "u", "bad") }.exceptionOrNull()!!
        check("app-password refusals say so", LoginHelper.friendly(e).contains("app-specific password"), { LoginHelper.friendly(e) })
    }

    // The scenario from the bug report: a correct password pasted with a trailing space.
    FakeImap("support@x.example", "Secret-123", "Authentication failed.").use { srv ->
        val tried = mutableListOf<String>()
        val result = runBlocking {
            LoginHelper.firstWorking("Secret-123 \u200B") { pw -> tried += pw; connectTo(srv.port, "support@x.example", pw) }
        }
        check("pasted password with invisible trailing characters now signs in", result.first == "Secret-123", { result.first })
        check("typed version tried first, then the cleaned one (exactly 2 attempts)", tried == listOf("Secret-123 \u200B", "Secret-123"), { tried.toString() })
    }
    FakeImap("u", "right", "Authentication failed.").use { srv ->
        var n = 0
        val e = runCatching { runBlocking { LoginHelper.firstWorking("wrong ") { pw -> n++; connectTo(srv.port, "u", pw) } } }.exceptionOrNull()
        check("a genuinely wrong password still fails, after only 2 attempts", e is AuthenticationFailedException && n == 2, { "n=$n $e" })
    }
    FakeImap("u", "right", "x").use { srv ->
        var n = 0
        runBlocking { LoginHelper.firstWorking("right") { pw -> n++; connectTo(srv.port, "u", pw) } }
        check("a correct clean password needs exactly one attempt (no extra lock-out risk)", n == 1)
    }

    FakeImap("u", "right", "[UNAVAILABLE] Too many failed attempts, try again later: this address is blocked").use { srv ->
        var blockedTries = 0
        val e = runCatching { runBlocking { LoginHelper.firstWorking("wrong ") { pw -> blockedTries++; connectTo(srv.port, "u", pw) } } }.exceptionOrNull()
        check("a 'blocked / too many attempts' reply stops after ONE attempt (no second try with the cleaned password)",
            e is AuthenticationFailedException && blockedTries == 1 && LoginHelper.looksBlocked(LoginHelper.serverReason(e)), { "tries=$blockedTries $e" })
    }
    check("looksBlocked: block wording yes, ordinary refusals and look-alike words no",
        LoginHelper.looksBlocked("Too many login failures") && LoginHelper.looksBlocked("rate limit exceeded") &&
            !LoginHelper.looksBlocked("Authentication failed.") && !LoginHelper.looksBlocked("Invalid credentials: please regenerate your key") && !LoginHelper.looksBlocked(null))

    var n = 0
    val net = runCatching { runBlocking { LoginHelper.firstWorking("a ") { n++; throw java.net.UnknownHostException("nope") } } }.exceptionOrNull()!!
    check("network errors are not retried with another password", n == 1 && LoginHelper.friendly(net).startsWith("Can't reach the server"), { "n=$n" })
    check("TLS problems get a plain-language message", LoginHelper.friendly(javax.mail.MessagingException("x", javax.net.ssl.SSLHandshakeException("PKIX path building failed"))).startsWith("Couldn't make a secure connection"))
    check("timeouts get a plain-language message", LoginHelper.friendly(javax.mail.MessagingException("x", java.net.SocketTimeoutException("t"))).startsWith("The server didn't answer"))
}
