package app.imapmail

import app.imapmail.data.tr
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.imapmail.data.GoogleAuth
import app.imapmail.data.Prefs
import app.imapmail.ui.ComposeScreen
import app.imapmail.ui.ImapMailTheme
import app.imapmail.ui.LockScreen
import app.imapmail.ui.LoginScreen
import app.imapmail.ui.MailViewModel
import app.imapmail.ui.MailboxScreen
import app.imapmail.ui.MessageScreen
import app.imapmail.ui.OutboxScreen
import app.imapmail.ui.RulesScreen
import app.imapmail.ui.Screen
import app.imapmail.ui.SettingsScreen
import app.imapmail.ui.SnoozedScreen
import app.imapmail.ui.parseExternalCompose
import app.imapmail.ui.ThreadScreen
import app.imapmail.ui.finishGoogleSignIn
import app.imapmail.ui.undo
import app.imapmail.ui.UpdatePrompt

class MainActivity : FragmentActivity() {

    private val vm: MailViewModel by viewModels()

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) handleIncoming(intent)
        setContent {
            val state by vm.state.collectAsStateWithLifecycle()
            val ctx = LocalContext.current
            val snackbar = remember { SnackbarHostState() }

            ImapMailTheme(state.settings.theme) {
                LaunchedEffect(state.toast) {
                    state.toast?.let {
                        Toast.makeText(ctx, it, Toast.LENGTH_LONG).show()
                        vm.consumeToast()
                    }
                }

                // The undo banner: shown while an action is waiting to be committed.
                LaunchedEffect(state.undo) {
                    val u = state.undo
                    if (u != null) {
                        val result = snackbar.showSnackbar(
                            message = u.label,
                            actionLabel = tr("Undo"),
                            duration = SnackbarDuration.Indefinite,
                        )
                        if (result == SnackbarResult.ActionPerformed) vm.undo()
                    }
                }

                // Hide the app's content in the recent-apps switcher when app lock is on.
                LaunchedEffect(state.settings.appLock) {
                    if (state.settings.appLock) {
                        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    }
                }

                LaunchedEffect(state.accounts.isNotEmpty()) {
                    if (state.accounts.isNotEmpty() && Build.VERSION.SDK_INT >= 33) {
                        val prefs = Prefs.get(ctx)
                        val granted = ContextCompat.checkSelfPermission(
                            ctx, Manifest.permission.POST_NOTIFICATIONS,
                        ) == PackageManager.PERMISSION_GRANTED
                        if (!granted && !prefs.askedNotificationPermission) {
                            prefs.askedNotificationPermission = true
                            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    }
                }

                BackHandler(enabled = state.stack.isNotEmpty() && !state.locked) { vm.back() }

                if (!state.locked) UpdatePrompt()

                Surface {
                    Box {
                        if (state.locked) {
                            LockScreen(onUnlock = vm::unlock)
                        } else {
                            when (state.screen) {
                                Screen.LOGIN -> LoginScreen(
                                    state = state,
                                    onLogin = vm::addAccount,
                                    onBack = if (state.accounts.isNotEmpty()) vm::back else null,
                                )
                                Screen.MAILBOX -> MailboxScreen(state, vm)
                                Screen.THREAD -> ThreadScreen(state, vm)
                                Screen.MESSAGE -> MessageScreen(state, vm)
                                Screen.COMPOSE -> ComposeScreen(state, vm)
                                Screen.OUTBOX -> OutboxScreen(state, vm)
                                Screen.SNOOZED -> SnoozedScreen(state, vm)
                                Screen.SETTINGS -> SettingsScreen(state, vm)
                                Screen.RULES -> RulesScreen(state, vm)
                            }
                        }
                        SnackbarHost(
                            hostState = snackbar,
                            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 96.dp),
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncoming(intent)
    }

    /** A mailto: link or Share-menu request opens the compose screen; each intent is handled once. */
    private fun handleIncoming(intent: Intent?) {
        val redirect = intent?.data?.takeIf { GoogleAuth.isRedirect(it) }
        if (redirect != null) {
            setIntent(Intent(this, MainActivity::class.java))
            vm.finishGoogleSignIn(redirect)
            return
        }
        val x = parseExternalCompose(intent) ?: return
        setIntent(Intent(this, MainActivity::class.java))
        vm.composeFromExternal(x)
    }

    override fun onStart() {
        super.onStart()
        vm.onForegrounded()
    }

    override fun onStop() {
        vm.onBackgrounded()
        super.onStop()
    }
}
