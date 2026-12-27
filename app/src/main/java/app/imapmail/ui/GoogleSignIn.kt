package app.imapmail.ui

import app.imapmail.data.tr
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.viewModelScope
import app.imapmail.data.GoogleAuth
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun GoogleSignInButton(enabled: Boolean) {
    if (!GoogleAuth.available) return
    val ctx = LocalContext.current
    OutlinedButton(
        onClick = { GoogleAuth.start(ctx) },
        enabled = enabled,
        modifier = Modifier.fillMaxWidth(),
    ) { Text(tr("Sign in with Google")) }
}

fun MailViewModel.finishGoogleSignIn(redirect: Uri) {
    viewModelScope.launch {
        try {
            val account = withContext(Dispatchers.IO) { GoogleAuth.finish(ctx, redirect) }
            // Signing in again replaces the same address and keeps its signature and saved mail.
            val old = state.value.accounts.firstOrNull { it.email.equals(account.email, ignoreCase = true) }
            addAccount(
                if (old == null) account
                else account.copy(id = old.id, signature = old.signature, notify = old.notify)
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(loginError = friendly(e), toast = friendly(e)) }
        }
    }
}
