package app.imapmail.ui

import app.imapmail.data.tr
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.imapmail.data.Account
import app.imapmail.data.ServerGuess
import java.util.UUID
import kotlinx.coroutines.delay

@Composable
fun LoginScreen(state: UiState, onLogin: (Account) -> Unit, onBack: (() -> Unit)?) {
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var imapHost by remember { mutableStateOf("") }
    var imapPort by remember { mutableStateOf("993") }
    var smtpHost by remember { mutableStateOf("") }
    var smtpPort by remember { mutableStateOf("465") }
    var serversEdited by remember { mutableStateOf(false) }
    var showServers by remember { mutableStateOf(false) }

    fun onEmailChange(value: String) {
        email = value
        if (!serversEdited) {
            ServerGuess.forEmail(value)?.let {
                imapHost = it.imapHost
                imapPort = it.imapPort.toString()
                smtpHost = it.smtpHost
                smtpPort = it.smtpPort.toString()
            }
        }
    }

    // After a "blocked / too many attempts" reply the button stays off for a few minutes, so we don't
    // keep hammering a server that is already refusing us.
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(state.loginBlockedUntil) {
        while (System.currentTimeMillis() < state.loginBlockedUntil) {
            now = System.currentTimeMillis()
            delay(1000)
        }
        now = System.currentTimeMillis()
    }
    val waitSeconds = ((state.loginBlockedUntil - now + 999) / 1000).coerceAtLeast(0)

    val valid = email.contains('@') && password.isNotEmpty() && imapHost.isNotBlank() &&
        smtpHost.isNotBlank() && imapPort.toIntOrNull() != null && smtpPort.toIntOrNull() != null

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (onBack != null) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, tr("Back")) }
        } else {
            Spacer(Modifier.height(32.dp))
        }
        if (onBack != null) {
            Text(tr("Add an account"), style = MaterialTheme.typography.headlineLarge)
        } else {
            PatronoraLogo(height = 56.dp)
            Spacer(Modifier.height(8.dp))
            Text(tr("Sign in"), style = MaterialTheme.typography.headlineMedium)
        }
        Text(
            tr("Sign in with any email account that supports IMAP and SMTP."),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))

        OutlinedTextField(
            value = email,
            onValueChange = ::onEmailChange,
            label = { Text(tr("Email address")) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
            modifier = Modifier.fillMaxWidth(),
            enabled = !state.busy,
        )
        OutlinedTextField(
            value = password,
            onValueChange = { password = it },
            label = { Text(tr("Password / app password")) },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
            enabled = !state.busy,
        )

        TextButton(onClick = { showServers = !showServers }) {
            Text(if (showServers) tr("Hide server settings") else tr("Server settings"))
        }

        if (showServers) {
            OutlinedTextField(
                value = imapHost,
                onValueChange = { imapHost = it; serversEdited = true },
                label = { Text(tr("IMAP server")) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = imapPort,
                onValueChange = { imapPort = it.filter(Char::isDigit); serversEdited = true },
                label = { Text(tr("IMAP port (SSL)")) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = smtpHost,
                onValueChange = { smtpHost = it; serversEdited = true },
                label = { Text(tr("SMTP server")) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = smtpPort,
                onValueChange = { smtpPort = it.filter(Char::isDigit); serversEdited = true },
                label = { Text(tr("SMTP port (465 SSL or 587 STARTTLS)")) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
            )
        }

        state.loginError?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        }

        Button(
            onClick = {
                onLogin(
                    Account(
                        id = UUID.randomUUID().toString(),
                        email = email.trim(),
                        password = password,
                        imapHost = imapHost.trim(),
                        imapPort = imapPort.toInt(),
                        smtpHost = smtpHost.trim(),
                        smtpPort = smtpPort.toInt(),
                    )
                )
            },
            enabled = valid && !state.busy && waitSeconds == 0L,
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (state.busy) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text(tr("Signing in…"))
                }
            } else if (waitSeconds > 0) {
                Text("Try again in %d:%02d".format(waitSeconds / 60, waitSeconds % 60))
            } else {
                Text(tr("Sign in"))
            }
        }

        GoogleSignInButton(enabled = !state.busy)

        Text(
            "Gmail, Outlook, Yahoo and iCloud require an app-specific password " +
                "(create one in your account's security settings) and IMAP enabled.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
