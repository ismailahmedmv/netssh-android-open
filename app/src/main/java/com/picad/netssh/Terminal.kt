package com.picad.netssh

import android.content.Context
import android.graphics.Typeface
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.termux.terminal.TerminalSession
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient

class NetViewClient(val view: () -> TerminalView?, val ctrl: MutableState<Boolean>, val alt: MutableState<Boolean>, val resized: () -> Unit) : TerminalViewClient {
    var fontPx = 36
    override fun onScale(scale: Float): Float {
        if (scale < 0.9f || scale > 1.1f) {
            fontPx = (fontPx * (if (scale > 1f) 1.08f else 0.93f)).toInt().coerceIn(16, 90); view()?.setTextSize(fontPx); resized(); return 1f
        }
        return scale
    }
    override fun onSingleTapUp(e: MotionEvent?) { view()?.let { v -> v.requestFocus(); (v.context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(v, 0) } }
    override fun shouldBackButtonBeMappedToEscape() = false
    override fun shouldEnforceCharBasedInput() = true
    override fun shouldUseCtrlSpaceWorkaround() = false
    override fun isTerminalViewSelected() = true
    override fun copyModeChanged(copyMode: Boolean) {}
    override fun onKeyDown(keyCode: Int, e: KeyEvent?, session: TerminalSession?) = false
    override fun onKeyUp(keyCode: Int, e: KeyEvent?) = false
    override fun onLongPress(event: MotionEvent?) = false
    override fun readControlKey() = ctrl.value
    override fun readAltKey() = alt.value
    override fun readShiftKey() = false
    override fun readFnKey() = false
    override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession?): Boolean { ctrl.value = false; alt.value = false; return false }
    override fun onEmulatorSet() {}
    override fun logError(tag: String?, message: String?) {}
    override fun logWarn(tag: String?, message: String?) {}
    override fun logInfo(tag: String?, message: String?) {}
    override fun logDebug(tag: String?, message: String?) {}
    override fun logVerbose(tag: String?, message: String?) {}
    override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) {}
    override fun logStackTrace(tag: String?, e: Exception?) {}
}

@Composable fun TerminalScreen(s: SshSession) {
    BackHandler { Sessions.active.value = null }
    val settings = Vault.state.value.settings
    val theme = themeNamed(settings.theme)
    val ctrl = remember { mutableStateOf(false) }; val alt = remember { mutableStateOf(false) }
    var viewRef by remember { mutableStateOf<TerminalView?>(null) }
    var sheet by remember { mutableStateOf("") }
    var plusMenu by remember { mutableStateOf(false) }; var sessMenu by remember { mutableStateOf(false) }
    val shown by rememberUpdatedState(s)   // the view stays when another session is chosen
    val client = remember { NetViewClient({ viewRef }, ctrl, alt) { shown.checkResize() } }
    DisposableEffect(Unit) { onDispose { viewRef?.let { v -> (v.context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(v.windowToken, 0) } } }
    var editing by remember { mutableStateOf<Host?>(null) }
    editing?.let { h -> HostEditor(h, { s.reconnect() }) { editing = null }; return }
    when (sheet) { "snip" -> { SnippetsScreen(s) { sheet = "" }; return }; "sftp" -> { SftpScreen(s) { sheet = "" }; return }; "ai" -> { AIToolsScreen(s.host) { sheet = "" }; return } }

    LaunchedEffect(s.end.value) { if (s.end.value != null) viewRef?.let { v -> (v.context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(v.windowToken, 0) } }   // room for the card
    // The icons in the phone's status bar must fit the terminal here, not the rest of the app.
    DisposableEffect(theme.light) { Look.terminalLight.value = theme.light; onDispose { Look.terminalLight.value = null } }

    fun key(seq: String) { s.send(seq); viewRef?.requestFocus() }
    fun arrow(c: Char) = key(if (s.term.emulator.isCursorKeysApplicationMode) "\u001bO$c" else "\u001b[$c")

    Column(Modifier.fillMaxSize().background(Color(theme.bg)).systemBarsPadding().imePadding()) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
        AndroidView(modifier = Modifier.fillMaxSize().padding(horizontal = 4.dp), factory = { ctx ->
            TerminalView(ctx, null).apply {
                setTerminalViewClient(client)
                client.fontPx = (settings.fontSize * resources.displayMetrics.scaledDensity).toInt()
                setTextSize(client.fontPx); setTypeface(Typeface.MONOSPACE)
                isFocusable = true; isFocusableInTouchMode = true
                s.applyTheme(); attachSession(s.term)
                viewRef = this; Sessions.viewRefresh = { if (viewRef === this) onScreenUpdated() }
                addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> post { shown.checkResize() } }
                post { requestFocus(); (ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(this, 0) }
            }
        }, update = { v -> if (v.mTermSession != s.term) { s.applyTheme(); v.attachSession(s.term); v.onScreenUpdated(); s.checkResize() } },
            onRelease = { viewRef = null; Sessions.viewRefresh = null })
        s.end.value?.let { e -> SessionEndCard(e, Modifier.align(Alignment.BottomCenter), { s.reconnect() }, s.saved?.let { h -> { editing = h } }) { Sessions.close(s) } }
        }

        Column(Modifier.fillMaxWidth().background(Panel).padding(horizontal = 8.dp, vertical = 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ChipButton(Icons.Default.ChevronLeft, "Hide terminal") { Sessions.active.value = null }
                Spacer(Modifier.width(6.dp))
                Row(Modifier.weight(1f).height(40.dp).clip(RoundedCornerShape(10.dp)).background(PillBg).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Terminal, null, tint = Accent, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(6.dp))
                    Text(s.title.value, color = Accent, fontSize = 13.sp, maxLines = 1, modifier = Modifier.weight(1f))
                    Icon(Icons.Default.Cancel, "Close session", tint = Accent, modifier = Modifier.size(20.dp).clickable { Sessions.close(s) })
                }
                Spacer(Modifier.width(6.dp))
                Box { ChipButton(Icons.Default.Add, "Add") { plusMenu = true }
                    DropdownMenu(plusMenu, { plusMenu = false }) {
                        DropdownMenuItem({ Text("Snippets") }, { plusMenu = false; sheet = "snip" }, leadingIcon = { Icon(Icons.Default.DataObject, null) })
                        DropdownMenuItem({ Text("SFTP Files") }, { plusMenu = false; sheet = "sftp" }, enabled = s.connected.value, leadingIcon = { Icon(Icons.Default.Folder, null) })
                        DropdownMenuItem({ Text("Install AI tools") }, { plusMenu = false; sheet = "ai" }, enabled = s.connected.value, leadingIcon = { Icon(Icons.Default.AutoAwesome, null) })
                        DropdownMenuItem({ Text("Paste") }, { plusMenu = false; Clip.paste()?.let { s.term.emulator.paste(it) } }, leadingIcon = { Icon(Icons.Default.ContentPaste, null) })
                        DropdownMenuItem({ Text("Duplicate session") }, { plusMenu = false; Sessions.connect(s.host) }, leadingIcon = { Icon(Icons.Default.ContentCopy, null) })
                    } }
                Spacer(Modifier.width(6.dp))
                Box { ChipButton(Icons.Default.GridView, "Sessions") { sessMenu = true }
                    DropdownMenu(sessMenu, { sessMenu = false }) {
                        Sessions.open.forEach { o -> DropdownMenuItem({ Text(o.title.value) }, { sessMenu = false; Sessions.active.value = o },
                            leadingIcon = { Icon(Icons.Default.Circle, null, tint = if (o.connected.value) Accent else Color.Gray, modifier = Modifier.size(10.dp)) }) }
                    } }
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    KeyText("shift\ntab") { key("\u001b[Z") }; KeyText("esc") { key("\u001b") }; KeyText("tab") { key("\t") }
                    KeyText("ctrl", ctrl.value) { ctrl.value = !ctrl.value }; KeyText("alt", alt.value) { alt.value = !alt.value }
                    KeyText("^C") { key("\u0003") }
                    KeyText("←") { arrow('D') }; KeyText("↑") { arrow('A') }; KeyText("↓") { arrow('B') }; KeyText("→") { arrow('C') }
                    listOf("/", "|", "-", "~", "_", ":", "*").forEach { c -> KeyText(c) { key(c) } }
                    KeyText("home") { key("\u001b[H") }; KeyText("end") { key("\u001b[F") }; KeyText("pgup") { key("\u001b[5~") }; KeyText("pgdn") { key("\u001b[6~") }
                }
                Spacer(Modifier.width(6.dp))
                ChipButton(Icons.Default.Keyboard, "Keyboard") { viewRef?.let { v -> v.requestFocus(); (v.context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).toggleSoftInput(0, 0) } }
            }
        }
    }
}

/** Over the terminal when it isn't connected: why, and what can be done about it. [edit] is null when the host was deleted. */
@Composable fun SessionEndCard(e: SessionEnd, modifier: Modifier, reconnect: () -> Unit, edit: (() -> Unit)?, again: String? = null, close: () -> Unit) =
    Column(modifier.padding(16.dp).widthIn(max = 480.dp).fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Panel).pointerInput(Unit) {}   // a tap here isn't for the terminal
        .verticalScroll(rememberScrollState()).padding(16.dp).semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(e.kind.title, color = Ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
        Text(e.message, color = Ink, fontSize = 15.sp)
        CardButton(again ?: e.kind.again, Accent, OnAccent, Modifier.fillMaxWidth(), reconnect)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (edit != null) CardButton("Edit host", Chip, Ink, Modifier.weight(1f), edit)
            CardButton("Close", Chip, Ink, Modifier.weight(1f), close)
        }
    }
@Composable private fun CardButton(label: String, bg: Color, fg: Color, modifier: Modifier, onClick: () -> Unit) =
    Button(onClick, modifier.heightIn(min = 48.dp), shape = RoundedCornerShape(12.dp), colors = ButtonDefaults.buttonColors(containerColor = bg, contentColor = fg)) { Text(label, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center) }

@Composable fun ChipButton(icon: androidx.compose.ui.graphics.vector.ImageVector, desc: String, onClick: () -> Unit) =
    Box(Modifier.size(44.dp, 40.dp).clip(RoundedCornerShape(10.dp)).background(Chip).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        Icon(icon, desc, tint = Ink, modifier = Modifier.size(22.dp)) }

@Composable fun KeyText(label: String, on: Boolean = false, onClick: () -> Unit) =
    Box(Modifier.height(36.dp).widthIn(min = 40.dp).clip(RoundedCornerShape(8.dp)).background(if (on) Accent else Color.Transparent).clickable(onClick = onClick).padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
        Text(label, color = if (on) OnAccent else Accent, fontSize = (if (label.contains("\n")) 10.sp else 15.sp).atMost(1.3f), textAlign = TextAlign.Center, lineHeight = 11.sp.atMost(1.3f)) }
