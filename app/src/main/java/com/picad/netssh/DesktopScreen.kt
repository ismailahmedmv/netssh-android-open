package com.picad.netssh

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView

// The page around the desktop's picture. Dark in every look.
private val Back = Color(0xFF0B0F14); private val Bar = Color(0xFF121820); private val Key = Color(0xFF222C38); private val Soft = Color(0xFFC9D3DD); private val Blue = Color(0xFF7FD1FF)
private val Watching = Color(0xFFB8F28A); private val Steering = Color(0xFFFFD08A)

private const val HELP_TRACKPAD = "Slide one finger to move the pointer\nTap to click, two-finger tap to right-click\nSlide two fingers to scroll, pinch to zoom\nTap twice and hold, then slide, to drag"
private const val HELP_TOUCH = "Tap where you want to click\nTwo-finger tap to right-click\nSlide two fingers to scroll, pinch to zoom\nTap twice and hold, then slide, to drag"

@OptIn(ExperimentalLayoutApi::class)
@Composable fun DesktopScreen(m: DesktopModel) {
    var editing by remember { mutableStateOf<Host?>(null) }
    editing?.let { h -> HostEditor(h, { m.reconnect() }) { editing = null }; return }
    var setup by remember { mutableStateOf(false) }
    if (setup) { DesktopSetupScreen(m.host, terminal = { val h = m.host; m.close(); Sessions.connect(h) }, open = { p -> if (p != null) m.foundPort = p; m.reconnect() }) { setup = false }; return }
    BackHandler { m.back() }
    DisposableEffect(Unit) { Look.terminalLight.value = false; onDispose { Look.terminalLight.value = null } }   // light icons in the phone's status bar
    val prefs = LocalContext.current.let { c -> remember { c.getSharedPreferences("desktop", Context.MODE_PRIVATE) } }
    var help by remember { mutableStateOf(false) }; var hint by remember { mutableStateOf(true) }
    fun helpOnce() { if (!prefs.getBoolean("help-seen", false)) help = true }
    LaunchedEffect(m.ready) { if (m.ready) helpOnce() else help = false }
    val low = LocalConfiguration.current.screenHeightDp < 480   // a phone on its side
    val typing = WindowInsets.isImeVisible

    Column(Modifier.fillMaxSize().background(Back).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)).imePadding()) {
        CompositionLocalProvider(LocalContentColor provides Color.White) {
            Box(Modifier.statusBarsPadding()) { if (!low || !typing) Header(m, low) }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                AndroidView({ c -> DesktopSurface(c, m).also { m.surface = it } }, Modifier.fillMaxSize().systemGestureExclusion(), update = { it.trackpad = m.trackpad })
                Column(Modifier.verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    m.note?.let { t -> Note(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) { Text(t) }; LaunchedEffect(t) { kotlinx.coroutines.delay(3_000); m.note = null } }
                    if (m.exposed) Note {
                        Text("Anyone on the internet can reach this desktop without SSH", color = Steering, fontWeight = FontWeight.SemiBold)
                        Text("Make the VNC server on ${m.host.title} listen on localhost only, or close its port in the firewall. NET SSH itself always goes through SSH.")
                        Text("OK", color = Blue, fontWeight = FontWeight.SemiBold, modifier = Modifier.clickable(role = Role.Button) { m.exposed = false }.padding(vertical = 12.dp).fillMaxWidth())
                    }
                    if (help) Note(Modifier.clickable(onClickLabel = "Close this help") { help = false; prefs.edit().putBoolean("help-seen", true).apply() }) {
                        Text("You are in control", fontWeight = FontWeight.SemiBold)
                        Text(if (m.trackpad) HELP_TRACKPAD else HELP_TOUCH, lineHeight = 20.sp)
                    }
                }
                if (hint && !m.control && m.state == DesktopModel.State.OPEN) {
                    Text("Pinch to zoom · drag to move", color = Soft, fontSize = 12.sp, modifier = Modifier.align(Alignment.BottomStart).padding(12.dp).clip(RoundedCornerShape(12.dp)).background(Back.copy(alpha = .75f)).padding(horizontal = 10.dp, vertical = 6.dp))
                    LaunchedEffect(Unit) { kotlinx.coroutines.delay(6_000); hint = false }
                }
                when (m.state) {
                    DesktopModel.State.OPEN -> {}
                    DesktopModel.State.CONNECTING -> if (m.question == null) Row(Modifier.align(Alignment.Center).padding(16.dp).clip(RoundedCornerShape(16.dp)).background(Key).padding(18.dp).semantics(true) { liveRegion = LiveRegionMode.Polite },
                        verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(20.dp), color = Blue, strokeWidth = 2.dp); Spacer(Modifier.width(12.dp)); Text("Connecting to ${m.host.title}…") }
                    DesktopModel.State.ENDED -> SessionEndCard(SessionEnd(if (m.seen) SessionEnd.Kind.LOST else SessionEnd.Kind.FAILED, if (m.nothing) m.problem + " NET SSH can look at what is missing. Looking changes nothing." else m.problem), Modifier.align(Alignment.BottomCenter), { if (m.nothing) setup = true else m.reconnect() }, Vault.host(m.host.id)?.let { h -> { editing = h } }, if (m.nothing) "Check server" else null) { m.close() }
                }
            }
            Box(Modifier.fillMaxWidth().background(Bar).navigationBarsPadding(), contentAlignment = Alignment.Center) {
                if (low) Row(verticalAlignment = Alignment.CenterVertically) { Keys(m, Modifier.weight(1f)); Tools(m, true, typing, Modifier.weight(1f), ::helpOnce) }
                else Column(Modifier.widthIn(max = 560.dp)) { Keys(m, Modifier); Tools(m, false, typing, Modifier, ::helpOnce) }
            }
        }
    }
    DesktopLoginDialog(m)
}

@Composable private fun Header(m: DesktopModel, low: Boolean) = Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = if (low) 2.dp else 8.dp), verticalAlignment = Alignment.CenterVertically) {
    Box(Modifier.size(48.dp).clip(CircleShape).background(Key).clickable(role = Role.Button) { m.close() }, contentAlignment = Alignment.Center) { Icon(Icons.Default.Close, "Close desktop", Modifier.size(20.dp)) }
    Column(Modifier.weight(1f).padding(horizontal = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(m.host.title, fontSize = 17.sp.atMost(1.3f), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text("VNC over SSH${m.delay?.let { " · $it ms" } ?: ""} · ${m.quality.label}", color = Soft, fontSize = 12.sp.atMost(1.2f), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    val c = if (m.control) Steering else Watching
    Row(Modifier.clip(CircleShape).background(c.copy(alpha = .18f)).padding(horizontal = 10.dp, vertical = 7.dp).semantics(true) { liveRegion = LiveRegionMode.Polite }, verticalAlignment = Alignment.CenterVertically) {
        Icon(if (m.control) Icons.Default.Mouse else Icons.Default.Visibility, null, Modifier.size(14.dp), c); Spacer(Modifier.width(5.dp))
        Text(if (m.control) "In control" else "View only", color = c, fontSize = 12.sp.atMost(1.2f), fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable private fun Note(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) = ProvideTextStyle(LocalTextStyle.current.copy(fontSize = 14.sp)) {
    Column(Modifier.widthIn(max = 460.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Back).pointerInput(Unit) { detectTapGestures { } }.then(modifier).padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp), content = content)
}

private val MORE_KEYS = listOf("Ctrl+Alt+Del" to 0, "Delete" to RfbKeys.DELETE, "Up" to RfbKeys.UP, "Down" to RfbKeys.DOWN, "Left" to RfbKeys.LEFT, "Right" to RfbKeys.RIGHT,
    "Home" to RfbKeys.HOME, "End" to RfbKeys.END, "Page Up" to RfbKeys.PAGE_UP, "Page Down" to RfbKeys.PAGE_DOWN)

@Composable private fun Keys(m: DesktopModel, modifier: Modifier) = Row(modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, top = 8.dp, bottom = 4.dp).alpha(if (m.ready) 1f else .45f), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
    val on = m.ready
    @Composable fun key(t: String, sym: Int) = KeyCap(t, false, on, Modifier.weight(1f)) { m.press(sym) }
    @Composable fun hold(t: String, sym: Int) = (sym in m.armed).let { down -> KeyCap(t, down, on, Modifier.weight(1f).semantics { selected = down }) { m.arm(sym) } }
    key("Esc", RfbKeys.ESCAPE); key("Tab", RfbKeys.TAB); hold("Ctrl", RfbKeys.CTRL); hold("Alt", RfbKeys.ALT); hold("Super", RfbKeys.SUPER)
    var open by remember { mutableStateOf(false) }
    Box(Modifier.weight(1f)) {
        KeyCap("F1–12", false, on, Modifier.semantics { contentDescription = "Function and arrow keys" }) { open = true }
        DropdownMenu(open, { open = false }) {
            (1..12).forEach { n -> DropdownMenuItem({ Text("F$n") }, { open = false; m.press(RfbKeys.f(n)) }) }
            HorizontalDivider()
            MORE_KEYS.forEach { (t, sym) -> DropdownMenuItem({ Text(t) }, { open = false; if (sym == 0) m.client?.press(RfbKeys.DELETE, listOf(RfbKeys.CTRL, RfbKeys.ALT)) else m.press(sym) }) }
        }
    }
}
@Composable private fun KeyCap(t: String, down: Boolean, enabled: Boolean, modifier: Modifier, tap: () -> Unit) =
    Box(modifier.fillMaxWidth().height(48.dp).clickable(enabled, role = Role.Button, onClick = tap).padding(vertical = 4.dp).clip(RoundedCornerShape(8.dp)).background(if (down) Blue else Key), contentAlignment = Alignment.Center) {
        Text(t, color = if (down) Back else Color.White, fontSize = 14.sp.atMost(1f), maxLines = 1, softWrap = false) }

@Composable private fun Tools(m: DesktopModel, low: Boolean, typing: Boolean, modifier: Modifier, help: () -> Unit) = Row(modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = if (low) 0.dp else 4.dp)) {
    val open = m.state == DesktopModel.State.OPEN; var menu by remember { mutableStateOf("") }; val each = Modifier.weight(1f)
    Tool("Keyboard", Icons.Default.Keyboard, typing && m.ready, m.ready, low, each) { m.surface?.keyboard(!typing) }
    Tool("Trackpad", Icons.Default.TouchApp, m.ready && m.trackpad, m.ready, low, each) { m.trackpad = !m.trackpad; help() }
    Tool("View only", Icons.Default.Visibility, !m.control, open, low, each) { m.changeControl(!m.control) }
    Box(each) {
        Tool("Clipboard", Icons.Default.ContentPaste, false, open, low, Modifier) { menu = "clip" }
        DropdownMenu(menu == "clip", { menu = "" }) {
            DropdownMenuItem({ Text("Send my clipboard to ${m.host.title}") }, { menu = ""; Clip.paste()?.let { m.client?.sendClipboard(it) } }, enabled = m.control)
            DropdownMenuItem({ Text("Copy the desktop's text") }, { menu = ""; m.copied?.let { t -> runCatching { Clip.copy(t) }.onFailure { m.note = "That text is too long for this phone's clipboard." } } }, enabled = m.copied != null)
        }
    }
    Box(each) {
        Tool("Quality", Icons.Default.Tune, false, true, low, Modifier) { menu = "quality" }
        DropdownMenu(menu == "quality", { menu = "" }) { RfbQuality.entries.forEach { q ->
            DropdownMenuItem({ Text(q.label) }, { menu = ""; m.quality = q }, trailingIcon = { if (q == m.quality) Icon(Icons.Default.Check, "Chosen") }) } }
    }
}
@Composable private fun Tool(t: String, icon: ImageVector, on: Boolean, enabled: Boolean, low: Boolean, modifier: Modifier, tap: () -> Unit) =
    Column(modifier.fillMaxWidth().heightIn(min = if (low) 48.dp else 56.dp).alpha(if (enabled) 1f else .45f).clickable(enabled, role = Role.Button, onClick = tap).semantics(true) { selected = on; if (low) contentDescription = t },
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        val c = if (on) Blue else Soft
        Icon(icon, null, Modifier.size(24.dp), c); if (!low) Text(t, color = c, fontSize = 11.sp.atMost(1.2f), maxLines = 1, textAlign = TextAlign.Center)
    }

/** Asks for the desktop's own password. Saved only when "Remember it" is ticked, encrypted like the others, and only after it worked. */
@Composable private fun DesktopLoginDialog(m: DesktopModel) {
    val q = m.question ?: return
    key(q) {
        val focus = remember { FocusRequester() }
        var user by remember { mutableStateOf(q.user) }; var pw by remember { mutableStateOf("") }; var keep by remember { mutableStateOf(false) }
        val complete = pw.isNotEmpty() && (!q.from.wantsUser || user.isNotBlank())
        fun connect() { if (complete) m.reply(DesktopAnswer(RfbLogin(if (q.from.wantsUser) user.trim() else "", pw), keep)) }
        AlertDialog(onDismissRequest = {},   // a tap beside it must not throw away what was typed
            title = { Text(if (q.from.wantsUser) "Sign in to the desktop of ${m.host.title}" else "Password for the desktop of ${m.host.title}", fontSize = 20.sp, lineHeight = 26.sp) },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (q.from.refused) Text("The desktop didn't accept that password. Try again.", color = Danger)
                else Text((if (q.from.wantsUser) "Use an account on that Mac." else "This is the VNC server's own password, not the one for SSH.") + " It answers on port ${q.from.port}.", color = Muted)
                if (q.from.wantsUser) OutlinedTextField(user, { user = it }, label = { Text("Username") }, singleLine = true, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next))
                OutlinedTextField(pw, { pw = it }, label = { Text("Password") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth().focusRequester(focus),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Go), keyboardActions = KeyboardActions(onGo = { connect() }))
                LaunchedEffect(Unit) { focus.requestFocus() }
                Row(Modifier.fillMaxWidth().toggleable(keep, role = Role.Checkbox) { keep = it }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(keep, null); Spacer(Modifier.width(12.dp)); Text("Remember it on this phone", color = Ink, fontSize = 15.sp) } } },
            confirmButton = { TextButton(::connect, enabled = complete) { Text("Connect") } },
            dismissButton = { TextButton({ m.close() }) { Text("Cancel") } })
    }
}
