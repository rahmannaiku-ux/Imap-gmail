package app.imapmail.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import app.imapmail.BuildConfig
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import javax.mail.AuthenticationFailedException

/** Google sign-in for installed apps: authorization code with PKCE, in the person's browser. */
object GoogleAuth {

    private const val PREFS = "google_auth"
    private const val TOKEN_URL = "https://oauth2.googleapis.com/token"
    private const val SCOPES = "openid email https://mail.google.com/"

    val available: Boolean get() = BuildConfig.GOOGLE_CLIENT_ID.isNotBlank()

    private val scheme: String
        get() = "com.googleusercontent.apps." + BuildConfig.GOOGLE_CLIENT_ID.removeSuffix(".apps.googleusercontent.com")

    private val redirectUri: String get() = "$scheme:/oauth2redirect"

    fun isRedirect(uri: Uri): Boolean = available && uri.scheme == scheme

    private fun random(): String {
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        return base64(bytes)
    }

    private fun base64(b: ByteArray): String =
        Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)

    fun start(ctx: Context) {
        val verifier = random()
        val state = random()
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("verifier", verifier).putString("state", state).apply()
        val challenge = base64(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        val url = Uri.parse("https://accounts.google.com/o/oauth2/v2/auth").buildUpon()
            .appendQueryParameter("client_id", BuildConfig.GOOGLE_CLIENT_ID)
            .appendQueryParameter("redirect_uri", redirectUri)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("scope", SCOPES)
            .appendQueryParameter("state", state)
            .appendQueryParameter("code_challenge", challenge)
            .appendQueryParameter("code_challenge_method", "S256")
            .build()
        ctx.startActivity(Intent(Intent.ACTION_VIEW, url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Exchanges the code in [redirect] for tokens and returns the Gmail account. Blocking. */
    fun finish(ctx: Context, redirect: Uri): Account {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val verifier = prefs.getString("verifier", null)
        val state = prefs.getString("state", null)
        check(verifier != null && state != null && redirect.getQueryParameter("state") == state) {
            "This sign-in has expired. Try again."
        }
        prefs.edit().clear().apply()
        val code = redirect.getQueryParameter("code") ?: error("Google sign-in was cancelled")
        val o = post(
            "client_id" to BuildConfig.GOOGLE_CLIENT_ID,
            "code" to code,
            "code_verifier" to verifier,
            "redirect_uri" to redirectUri,
            "grant_type" to "authorization_code",
        )
        // The ID token comes straight from Google over TLS; it is only read for the address.
        val payload = o.getString("id_token").split('.')[1]
        val email = JSONObject(String(Base64.decode(payload, Base64.URL_SAFE))).getString("email")
        check(o.optString("scope").contains("https://mail.google.com/")) { "Access to Gmail was not allowed" }
        return Account(
            id = java.util.UUID.randomUUID().toString(),
            email = email,
            password = o.getString("refresh_token"),
            imapHost = "imap.gmail.com",
            smtpHost = "smtp.gmail.com",
            oauth = true,
        )
    }

    private val cache = HashMap<String, Pair<String, Long>>()

    /** A valid access token, refreshed shortly before it expires. Blocking. */
    @Synchronized
    fun accessToken(refreshToken: String): String {
        cache[refreshToken]?.let { (token, expires) -> if (System.currentTimeMillis() < expires) return token }
        val o = post(
            "client_id" to BuildConfig.GOOGLE_CLIENT_ID,
            "refresh_token" to refreshToken,
            "grant_type" to "refresh_token",
        )
        val token = o.getString("access_token")
        cache[refreshToken] = token to System.currentTimeMillis() + (o.optLong("expires_in", 3600) - 60) * 1000
        return token
    }

    private fun post(vararg form: Pair<String, String>): JSONObject {
        val c = URL(TOKEN_URL).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.doOutput = true
            c.connectTimeout = 15_000
            c.readTimeout = 30_000
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            val body = form.joinToString("&") { (k, v) -> "$k=" + URLEncoder.encode(v, "UTF-8") }
            c.outputStream.use { it.write(body.toByteArray()) }
            if (c.responseCode == 200) return JSONObject(c.inputStream.bufferedReader().readText())
            val reason = c.errorStream?.bufferedReader()?.readText().orEmpty()
            // invalid_grant: access was revoked or expired, so the person has to sign in again.
            if (reason.contains("invalid_grant")) throw AuthenticationFailedException("Google sign-in expired. Sign in again.")
            error("Google sign-in failed (HTTP ${c.responseCode})")
        } finally {
            c.disconnect()
        }
    }
}
