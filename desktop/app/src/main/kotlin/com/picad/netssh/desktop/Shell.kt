package com.picad.netssh.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.window.WindowDraggableArea
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.WindowScope
import com.picad.netssh.*

class WindowButtons(val maximized: Boolean, val minimize: () -> Unit, val maximize: () -> Unit, val close: () -> Unit)

/** The whole window: title bar with the tabs, then the vault or a terminal, then the dialogs. */
@Composable fun WindowScope.Shell(app: App, buttons: WindowButtons, quit: () -> Unit) = CompositionLocalProvider(LocalOverlays provides app.overlays) {
    val settings = Vault.state.collectAsState().value.settings
    LaunchedEffect(settings) { app.apply(settings) }
    Column(Modifier.fillMaxSize().background(Ui.page)) {
        if (!app.fullScreen) WindowDraggableArea(Modifier.pointerInput(Unit) { detectTapGestures(onDoubleTap = { buttons.maximize() }) }) { TitleBar(app, buttons) }
        Box(Modifier.weight(1f)) { when (val t = app.active) { null -> VaultScreen(app); is Tab -> TerminalScreen(app, t); is DesktopTab -> key(t.id) { DesktopScreen(app, t.model) } } }
    }
    Dialogs(app, quit)
}

@Composable private fun TitleBar(app: App, buttons: WindowButtons) = Row(Modifier.fillMaxWidth().height(44.dp).background(Ui.strip).padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
    Glyph(Icon.TERMINAL, 18.dp, Ui.accent); Txt("NET SSH", Modifier.padding(start = 10.dp, end = 18.dp), 13.sp, weight = FontWeight.SemiBold)
    Row(Modifier.weight(1f).fillMaxHeight(), Arrangement.spacedBy(2.dp), Alignment.Bottom) {
        Row(Modifier.weight(1f, false).horizontalScroll(rememberScrollState()), Arrangement.spacedBy(2.dp), Alignment.Bottom) {
            TabHead("Vault", app.active == null, Ui.page, Ui.ink, null, { app.select(null) }, close = null)
            app.tabs.forEach { t -> key(t.id) {
                when (t) {
                    is Tab -> {
                        val up by t.session.status.collectAsState(); val theme = themeNamed(Vault.state.collectAsState().value.settings.theme)
                        TabHead(t.host.title, app.active === t, Color(theme.bg), if (theme.light) Ui.ink else Ui.Dark.ink, up, { app.select(t) }) { app.close(t) }
                    }
                    is DesktopTab -> TabHead(t.host.title, app.active === t, Ui.Dark.panel, Ui.Dark.ink, t.model.status, { app.select(t) }, Icon.DESKTOP) { app.close(t) }
                }
            } }
        }
        IconBtn(Icon.PLUS, "New tab", size = 34.dp, glyph = 14.dp) { app.show(Page.HOSTS) }
    }
    WindowButton(Icon.MINIMIZE, "Minimize", false, buttons.minimize)
    WindowButton(if (buttons.maximized) Icon.RESTORE else Icon.MAXIMIZE, if (buttons.maximized) "Restore" else "Maximize", false, buttons.maximize)
    WindowButton(Icon.CLOSE, "Close", true, buttons.close)
}

@Composable private fun TabHead(title: String, on: Boolean, fill: Color, ink: Color, status: SessionStatus?, pick: () -> Unit, icon: Icon? = null, close: (() -> Unit)?) {
    val s = source(); val hover by s.collectIsHoveredAsState(); val view = remember { BringIntoViewRequester() }
    LaunchedEffect(on) { if (on) view.bringIntoView() }
    val shape = RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp)
    Row(Modifier.bringIntoViewRequester(view).height(34.dp).widthIn(max = 220.dp).clip(shape).background(if (on) fill else if (hover) Ui.page.copy(alpha = .5f) else Color.Transparent).ring(s, shape)
        .hoverable(s).selectable(on, s, null, role = Role.Tab, onClick = pick).padding(start = if (close == null) 16.dp else 14.dp, end = if (close == null) 16.dp else 6.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        if (status != null) Box(Modifier.size(7.dp).clip(CircleShape).background(when (status) { SessionStatus.CONNECTED -> Color(0xFF22C55E); SessionStatus.CONNECTING -> Color(0xFFE0A800); else -> Ui.idle })
            .semantics { contentDescription = when (status) { SessionStatus.CONNECTED -> "Connected"; SessionStatus.CONNECTING -> "Connecting"; else -> "Disconnected" } })
        if (icon != null) Glyph(icon, 14.dp, if (on) ink else Ui.soft)
        Txt(title, Modifier.weight(1f, false), 13.sp, if (on) ink else Ui.soft, if (on) FontWeight.SemiBold else FontWeight.Normal, lines = 1)
        if (close != null) Box(Modifier.size(20.dp)) { if (on || hover) IconBtn(Icon.CLOSE, "Close $title", dark = on && ink != Ui.ink, size = 20.dp, glyph = 10.dp, onClick = close) }
    }
}

@Composable private fun WindowButton(icon: Icon, label: String, close: Boolean, onClick: () -> Unit) {
    val s = source(); val hover by s.collectIsHoveredAsState()
    Box(Modifier.width(46.dp).fillMaxHeight().background(if (!hover) Color.Transparent else if (close) Color(0xFFC42B1C) else Color(0xFFCDD3DD)).clickable(s, null, role = Role.Button, onClick = onClick)
        .semantics { contentDescription = label }, Alignment.Center) { Glyph(icon, 13.dp, if (hover && close) Color.White else Ui.soft, 1.6f) }
}

// ---- Vault

@Composable fun VaultScreen(app: App) = Row(Modifier.fillMaxSize().background(Ui.page)) {
    Column(Modifier.width(232.dp).fillMaxHeight().padding(horizontal = 10.dp, vertical = 16.dp), Arrangement.spacedBy(2.dp)) {
        Page.entries.forEach { p ->
            if (p == Page.SYNC) Box(Modifier.padding(horizontal = 4.dp, vertical = 10.dp).fillMaxWidth().height(1.dp).background(Ui.line))
            NavItem(p.title, app.page == p) { app.page = p }
        }
        Spacer(Modifier.weight(1f))
        if (app.page != Page.SYNC) SyncCard { app.page = Page.SYNC }
    }
    Box(Modifier.width(1.dp).fillMaxHeight().background(Ui.line))
    Box(Modifier.weight(1f).padding(horizontal = 28.dp, vertical = 24.dp)) {
        when (app.page) {
            Page.HOSTS -> HostsPage(app); Page.KEYS -> KeysPage(app); Page.SNIPPETS -> SnippetsPage(app); Page.FORWARDS -> ForwardsPage(app)
            Page.KNOWN -> KnownHostsPage(app); Page.SYNC -> SyncPage(app); Page.SETTINGS -> SettingsPage(app)
        }
    }
}

@Composable private fun NavItem(text: String, on: Boolean, pick: () -> Unit) {
    val s = source(); val hover by s.collectIsHoveredAsState()
    Row(Modifier.fillMaxWidth().clip(R8).background(if (on) Ui.chosen else if (hover) Ui.press else Color.Transparent).ring(s).selectable(on, s, null, role = Role.Tab, onClick = pick)
        .padding(start = if (on) 12.dp else 25.dp, end = 12.dp, top = 9.dp, bottom = 9.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
        if (on) Box(Modifier.size(3.dp, 16.dp).clip(RoundedCornerShape(2.dp)).background(Ui.accent))
        Txt(text, color = if (on) Ui.ink else Ui.soft, weight = if (on) FontWeight.SemiBold else FontWeight.Normal, lines = 1)
    }
}

// ---- Dialogs

@Composable internal fun Dialogs(app: App, quit: () -> Unit) {
    app.editing?.let { key(it) { HostEditor(app, it, { app.edited?.invoke() }) { app.editing = null; app.edited = null } } }
    app.installing?.let { (h, k) -> InstallKeyDialog(app, h, k) { app.installing = null } }
    app.closing?.let { t ->
        Confirm("Close ${t.host.title}?", (t as? Tab)?.files?.closingWarning ?: "It is still connected. Programs running in this tab will stop.", "Close tab", true, onClose = { app.closing = null }) { app.closeNow(t) }
    }
    if (app.quitting) {
        val n = app.tabs.count(app::busy)
        Confirm("Close NET SSH?", app.tabs.firstNotNullOfOrNull { (it as? Tab)?.files?.closingWarning } ?: if (n == 1) "One connection is still open and will be closed." else "$n connections are still open and will be closed.",
            "Close", true, onClose = { app.quitting = false }, onOk = quit)
    }
    SyncDeleteQuestion()
    app.questions.firstOrNull()?.let { x -> key(x) { HostKeyDialog(x) } }
    app.problem?.let { Confirm("Something went wrong", it, onClose = { app.problem = null }) }
}

@Composable private fun HostKeyDialog(x: KeyQuestion) {
    val q = x.about; val opened = remember { System.nanoTime() }
    // The question can open while someone types or clicks elsewhere, so a new key needs a click, or Tab and Enter, and not in the first moment.
    fun answer(yes: Boolean) { if (!yes || System.nanoTime() - opened > 600_000_000) x.answer.complete(yes) }
    Modal(if (q.changed) "The key of ${q.host} has changed" else "Connect to ${q.host} for the first time?", { answer(false) }, 520.dp, buttons = {
        if (q.changed) Btn("OK", kind = Kind.PRIMARY) { answer(false) }
        else { Btn("Cancel") { answer(false) }; Btn("Trust and connect", kind = Kind.PRIMARY) { answer(true) } }
    }) {
        Hint(if (q.changed) "The connection was refused. Someone may be intercepting it, or the server was reinstalled. If you know why it changed, remove ${q.host} from Known Hosts and connect again."
            else "This PC doesn't know this server yet. If you can, compare the fingerprint with the one your server shows. NET SSH remembers it and warns you if it ever changes.")
        Column(Modifier.fillMaxWidth().clip(R8).background(Ui.page).border(1.dp, Ui.line, R8).padding(12.dp), Arrangement.spacedBy(4.dp)) {
            Txt(q.type, size = 12.sp, color = Ui.muted, mono = true); androidx.compose.foundation.text.selection.SelectionContainer { Txt(q.fingerprint, size = 13.sp, mono = true) }
        }
    }
}
