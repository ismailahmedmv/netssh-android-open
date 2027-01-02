package com.picad.netssh

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity


class MainActivity : FragmentActivity() {
    private var unlocked by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Clip.ctx = applicationContext
        enableEdgeToEdge(statusBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT), navigationBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        unlocked = !Vault.s.settings.biometricLock
        blockScreenshots(Vault.s.settings.blockScreenshots)   // before the first frame
        setContent {
            val st = Vault.state.value.settings
            val sysDark = androidx.compose.foundation.isSystemInDarkTheme()
            val p = paletteFor(st.uiStyle, st.appearance, sysDark)
            if (Look.p.value != p) Look.p.value = p   // before anything is drawn, or the first picture has the wrong colors
            val darkBars = Look.terminalLight.value?.let { !it } ?: p.dark
            LaunchedEffect(darkBars) {
                val bar = if (darkBars) androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                          else androidx.activity.SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                enableEdgeToEdge(statusBarStyle = bar, navigationBarStyle = bar)
            }
            val scheme = if (p.dark) darkColorScheme(primary = p.accent, onPrimary = p.onAccent, background = p.solid, surface = p.panel, onSurface = p.ink, onBackground = p.ink,
                    surfaceContainer = p.panel, surfaceContainerHigh = p.panel, surfaceContainerHighest = p.chip, onSurfaceVariant = p.muted, secondaryContainer = p.accent.copy(alpha = .18f), onSecondaryContainer = p.accent)
                else lightColorScheme(primary = p.accent, onPrimary = p.onAccent, background = p.solid, surface = p.panel, onSurface = p.ink, onBackground = p.ink,
                    surfaceContainer = p.panel, surfaceContainerHigh = p.panel, surfaceContainerHighest = p.chip, onSurfaceVariant = p.muted, secondaryContainer = p.accent.copy(alpha = .18f), onSecondaryContainer = p.accent)
            MaterialTheme(colorScheme = scheme) {
                Surface(Modifier.fillMaxSize().wallpaper(p), color = Color.Transparent) {
                    if (!unlocked) LockScreen { authenticate() } else {   // dialogs draw above everything, so none while locked
                        Root(); HostKeyDialog(); PasswordDialog(); SignInDialog(); SyncDeleteQuestion()
                        LaunchedEffect(Account.link.value) { Account.link.value?.let { Account.link.value = null; Account.handleCallback(it) } }
                    }
                }
            }
            val keepOn = Vault.state.value.settings.keepScreenOn && (Sessions.open.isNotEmpty() || Sessions.desktop.value != null)
            LaunchedEffect(keepOn) { if (keepOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            val block = Vault.state.value.settings.blockScreenshots
            LaunchedEffect(block) { blockScreenshots(block) }
            val locks = Vault.state.value.settings.biometricLock   // the picture in recent apps would show what the lock hides
            LaunchedEffect(locks) { if (android.os.Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(!locks) }
        }
        if (!unlocked) authenticate()
        // Only a link the user just opened, not the same one again when Android restores the app.
        if (savedInstanceState == null && intent.flags and android.content.Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0)
            intent.data?.let { if (it.scheme == "netssh") Account.link.value = it }
    }

    override fun onResume() { super.onResume(); SyncCenter.resumed() }
    override fun onPause() { super.onPause(); SyncCenter.paused() }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        intent.data?.let { if (it.scheme == "netssh") Account.link.value = it }
    }

    /** Also hides the app in recent apps. Dialogs and menus have their own windows, but Compose copies this flag to them when they open. */
    private fun blockScreenshots(on: Boolean) = if (on) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE) else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)

    private fun authenticate() {
        val bm = BiometricManager.from(this)
        val auth = BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL
        if (bm.canAuthenticate(auth) != BiometricManager.BIOMETRIC_SUCCESS) { unlocked = true; return }
        authenticating = true
        BiometricPrompt(this, ContextCompat.getMainExecutor(this), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) { authenticating = false; stoppedAt = 0L; unlocked = true }
            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) { authenticating = false }   // stays locked; the Unlock button tries again
        }).authenticate(BiometricPrompt.PromptInfo.Builder().setTitle("Unlock NET SSH").setAllowedAuthenticators(auth).build())
    }

    // ---- Lock again after more than a minute in the background ----
    private var authenticating = false   // an unlock prompt is open
    private var stoppedAt = 0L           // when the app left the screen; 0 = it did not

    override fun onStop() { super.onStop(); Sessions.desktop.value?.away(!isChangingConfigurations); if (!isChangingConfigurations) stoppedAt = android.os.SystemClock.elapsedRealtime() }
    override fun onStart() {
        super.onStart()
        Sessions.desktop.value?.watch(true)
        if (stoppedAt != 0L) Sessions.returned()
        val away = stoppedAt != 0L && android.os.SystemClock.elapsedRealtime() - stoppedAt > 60_000
        stoppedAt = 0L
        if (!away || !Vault.s.settings.biometricLock) return
        unlocked = false
        // On older Android the PIN screen itself stops this activity, so never open a second prompt over one still waiting for its answer.
        if (!authenticating) authenticate()
    }
}

@Composable fun LockScreen(onUnlock: () -> Unit) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(">_", color = Cyan, fontSize = 56.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(16.dp)); Text("NET SSH is locked", color = Ink, fontSize = 20.sp)
        Spacer(Modifier.height(24.dp)); Button(onClick = onUnlock) { Icon(Icons.Default.Fingerprint, null); Spacer(Modifier.width(8.dp)); Text("Unlock") }
    }
}

/** False for a moment after [question] appears, so a tap meant for whatever was there before does not answer it. */
@Composable fun readyToAnswer(question: Any): Boolean {
    var ready by remember(question) { mutableStateOf(false) }
    LaunchedEffect(question) { kotlinx.coroutines.delay(600); ready = true }
    return ready
}

/** A key that changed never gets here: that connection is refused with a warning. */
@Composable fun HostKeyDialog() {
    val p = Sessions.hostKeyPrompt.value ?: return
    val ready = readyToAnswer(p)
    fun answer(ok: Boolean) { p.answer.complete(ok); Sessions.hostKeyPrompt.value = null }
    AlertDialog(onDismissRequest = {},
        title = { Text("First time connecting to this server. Trust it?", fontSize = 20.sp, lineHeight = 26.sp) },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            Text(p.address, color = Ink, fontWeight = FontWeight.SemiBold)
            Text("If you can, check that this fingerprint matches the one your server or provider shows:", modifier = Modifier.padding(vertical = 6.dp))
            Text("${p.type}\n${p.fingerprint}", fontFamily = FontFamily.Monospace, fontSize = 13.sp,
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Chip).padding(horizontal = 12.dp, vertical = 10.dp)) } },
        confirmButton = { TextButton({ answer(true) }, enabled = ready) { Text("Trust") } },
        dismissButton = { TextButton({ answer(false) }, enabled = ready) { Text("Cancel") } })
}

/** Asks for a password that isn't saved. It is saved only when "Remember it" is ticked, encrypted like the others, and only after it worked. */
@Composable fun PasswordDialog() {
    val p = Sessions.passwordPrompt.value ?: return
    key(p) {
        val q = p.question; val focus = remember { FocusRequester() }
        var pw by remember { mutableStateOf("") }; var keep by remember { mutableStateOf(q.remember) }
        fun answer(a: PasswordAnswer?) { p.answer.complete(a); Sessions.passwordPrompt.value = null }
        fun connect() { if (pw.isNotEmpty()) answer(PasswordAnswer(pw, keep)) }
        AlertDialog(onDismissRequest = {},   // a tap beside it must not throw away what was typed
            title = { Text("Password for ${q.user}@${q.address}", fontSize = 20.sp, lineHeight = 26.sp) },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (q.refused) Text("The server didn't accept the password. Try again, or use an SSH key if this server takes no passwords.", color = Danger)
                OutlinedTextField(pw, { pw = it }, label = { Text("Password") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth().focusRequester(focus),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Go), keyboardActions = KeyboardActions(onGo = { connect() }))
                LaunchedEffect(Unit) { focus.requestFocus() }   // in here, because the field exists only once the dialog is drawn
                Row(Modifier.fillMaxWidth().toggleable(keep, role = Role.Checkbox) { keep = it }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(keep, null); Spacer(Modifier.width(12.dp)); Text("Remember it on this phone", color = Ink, fontSize = 15.sp) } } },
            confirmButton = { TextButton(::connect, enabled = pw.isNotEmpty()) { Text("Connect") } },
            dismissButton = { TextButton({ answer(null) }) { Text("Cancel") } })
    }
}

@Composable fun SignInDialog() {
    val q = Account.signInQuestion.value ?: return
    val ready = readyToAnswer(q)
    AlertDialog(onDismissRequest = { if (ready) Account.signInQuestion.value = null },
        title = { Text("Sign in to NET SSH as ${q.email ?: "this account"}?") },
        text = { Text("Only continue if this is your account. Sync will use it from now on.") },
        confirmButton = { TextButton({ Account.signInQuestion.value = null; Account.acceptCallback(q.link) }, enabled = ready) { Text("Sign in") } },
        dismissButton = { TextButton({ Account.signInQuestion.value = null }, enabled = ready) { Text("Cancel") } })
}

enum class Tab(val label: String, val icon: androidx.compose.ui.graphics.vector.ImageVector) {
    Vaults("Vaults", Icons.Default.Dns), Connections("Connections", Icons.Default.Terminal), Settings("Settings", Icons.Default.Settings)
}

@Composable fun Root() {
    val active = Sessions.active.value
    var tab by rememberSaveable { mutableStateOf(Tab.Vaults) }
    Sessions.desktop.value?.let { key(it) { DesktopScreen(it) }; return }
    if (active != null) { TerminalScreen(active); return }
    val p = Look.p.value
    val icon: @Composable (Tab) -> Unit = { t -> if (t == Tab.Connections && Sessions.open.isNotEmpty()) BadgedBox({ Badge(containerColor = Accent, contentColor = OnAccent) { Text("${Sessions.open.size}") } }) { Icon(t.icon, t.label) } else Icon(t.icon, t.label) }
    Scaffold(containerColor = Navy, bottomBar = {
        if (p.glass) Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 10.dp)) {
            Row(Modifier.weight(1f).height(64.dp).card(32.dp, p.bar), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                Tab.entries.forEach { t -> val on = tab == t
                    Column(Modifier.weight(1f).clickable { tab = t }, horizontalAlignment = Alignment.CenterHorizontally) {
                        CompositionLocalProvider(LocalContentColor provides if (on) Accent else Muted) { icon(t); Text(t.label, fontSize = 11.sp.atMost(1.4f), fontWeight = FontWeight.SemiBold, maxLines = 1) } } }
            }
        } else NavigationBar(containerColor = p.bar, tonalElevation = 0.dp) {
            Tab.entries.forEach { t -> NavigationBarItem(selected = tab == t, onClick = { tab = t }, icon = { icon(t) }, label = { Text(t.label, fontSize = 12.sp.atMost(1.3f), maxLines = 1) },
                colors = NavigationBarItemDefaults.colors(selectedIconColor = Accent, indicatorColor = Color.Transparent, selectedTextColor = Accent, unselectedIconColor = Muted, unselectedTextColor = Muted)) }
        }
    }) { pad ->
        Box(Modifier.padding(pad).consumeWindowInsets(pad).fillMaxSize().background(Navy)) {
            when (tab) { Tab.Vaults -> VaultScreen(); Tab.Connections -> ConnectionsScreen(); Tab.Settings -> SettingsScreen() }
        }
    }
}
