package app.imapmail

import android.app.Application
import app.imapmail.data.GoogleAuth
import app.imapmail.data.L10n
import app.imapmail.data.OAuthTokens

class MailApp : Application() {
    override fun onCreate() {
        super.onCreate()
        L10n.load(this)
        OAuthTokens.provider = GoogleAuth::accessToken
    }
}
