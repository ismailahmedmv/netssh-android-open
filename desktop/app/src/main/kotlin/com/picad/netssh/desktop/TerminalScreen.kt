package com.picad.netssh.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.picad.netssh.*
import java.awt.image.BufferedImage
import javax.swing.JComponent

@Composable fun TerminalScreen(app: App, t: Tab) = Row(Modifier.fillMaxSize().background(Ui.Dark.panel)) {
    val settings = Vault.state.collectAsState().value.settings; val back = Color(themeNamed(settings.theme).bg)
    Column(Modifier.weight(1f)) {
        // The gap at the left leaves the window's edge free for resizing: the Swing view takes every click on it.
        Box(Modifier.weight(1f).fillMaxWidth().background(back).padding(start = 14.dp, top = 10.dp)) { Terminals(app, back) }
        StatusBar(app, t)
    }
    Box(Modifier.width(1.dp).fillMaxHeight().background(Ui.Dark.line))
    key(t.id) { SidePanel(app, t) }
}

/** The Swing terminals. Swing draws over everything in Compose, so while a dialog is open a still picture takes their place. */
@Composable private fun Terminals(app: App, back: Color) {
    val covered = app.overlays.value > 0
    val still = remember(covered) { if (covered) picture(app.deck.panel) else null }
    if (still != null) Image(still, null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
    else if (!covered) {
        SwingPanel(back, { app.deck.panel }, Modifier.fillMaxSize())   // the color shows until Swing has drawn; the default is white
        LaunchedEffect(Unit) { (app.active as? Tab)?.view?.focus() }
    }
}

private fun picture(c: JComponent): ImageBitmap? {
    if (c.width <= 0 || c.height <= 0 || !c.isShowing) return null
    val scale = c.graphicsConfiguration?.defaultTransform?.scaleX ?: 1.0
    val image = BufferedImage((c.width * scale).toInt(), (c.height * scale).toInt(), BufferedImage.TYPE_INT_RGB)
    val g = image.createGraphics(); g.scale(scale, scale); c.paint(g); g.dispose()
    return image.toComposeImageBitmap()
}

@Composable private fun StatusBar(app: App, t: Tab) {
    val status by t.session.status.collectAsState(); val columns by t.view.columns.collectAsState(); val rows by t.view.rows.collectAsState()
    Box(Modifier.fillMaxWidth().height(1.dp).background(Ui.Dark.line))
    Row(Modifier.fillMaxWidth().height(29.dp).padding(horizontal = 16.dp), Arrangement.spacedBy(18.dp), Alignment.CenterVertically) {
        @Composable fun Part(text: String, modifier: Modifier = Modifier) = Txt(text, modifier, 12.sp, Ui.Dark.muted, lines = 1)
        Row(Modifier.weight(1f), Arrangement.spacedBy(18.dp)) {
            Part(t.host.address, Modifier.weight(1f, false))
            Part(Vault.key(t.host.keyId ?: Vault.identity(t.host.identityId)?.keyId)?.let { "${keyType(it.type)} key" } ?: "Password")
            Part("xterm-256color · $columns×$rows")
        }
        when (status) {
            SessionStatus.CONNECTED -> Part("Ctrl+Shift+C / V copy, paste")
            SessionStatus.CONNECTING -> Part("Connecting…")
            SessionStatus.DISCONNECTED -> { Part("Disconnected"); TextBtn("Connect again", color = Ui.Dark.link, size = 12.sp) { app.reconnect(t) } }
        }
    }
}

@Composable private fun SidePanel(app: App, t: Tab) = Column(Modifier.width(279.dp).fillMaxHeight().background(Ui.Dark.panel).padding(16.dp), Arrangement.spacedBy(10.dp)) {
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp)) {
        Side.entries.forEach { p ->
            val s = source(); val hover by s.collectIsHoveredAsState(); val on = t.side == p
            Box(Modifier.weight(1f).height(32.dp).clip(RoundedCornerShape(7.dp)).background(if (on) Ui.Dark.chosen else if (hover) Ui.Dark.hover else Color.Transparent).ring(s, RoundedCornerShape(7.dp), Ui.Dark.link)
                .selectable(on, s, null, role = Role.Tab) { t.side = p }, Alignment.Center) { Txt(p.title, size = 13.sp, color = if (on) Color.White else Ui.Dark.soft, weight = if (on) FontWeight.SemiBold else FontWeight.Normal) }
        }
    }
    when (t.side) { Side.SNIPPETS -> SnippetSide(t); Side.SFTP -> FilesSide(app, t); Side.FORWARDS -> ForwardSide(app, t) }
}

@Composable private fun ColumnScope.Foot(text: String) = Txt(text, size = 12.sp, color = Ui.Dark.muted, lineHeight = 18.sp)

/** The two-line boxes of the side panel. */
@Composable private fun Item(title: String, detail: String, enabled: Boolean = true, onClick: (() -> Unit)? = null) {
    val s = source(); val hover by s.collectIsHoveredAsState(); val shape = RoundedCornerShape(9.dp)
    Column(Modifier.fillMaxWidth().clip(shape).background(if (hover && onClick != null && enabled) Ui.Dark.hover else Ui.Dark.item).border(1.dp, Ui.Dark.line, shape).ring(s, shape, Ui.Dark.link)
        .then(if (onClick != null) Modifier.clickable(s, null, enabled, role = Role.Button, onClick = onClick) else Modifier).padding(horizontal = 12.dp, vertical = 10.dp), Arrangement.spacedBy(3.dp)) {
        Txt(title, size = 13.sp, color = if (enabled) Ui.Dark.ink else Ui.Dark.muted, weight = FontWeight.SemiBold, lines = 1); Txt(detail, size = 12.sp, color = Ui.Dark.muted, mono = true, lines = 1)
    }
}

@Composable private fun ColumnScope.SnippetSide(t: Tab) {
    val snippets = Vault.state.collectAsState().value.snippets; val status by t.session.status.collectAsState()
    var asking by remember { mutableStateOf<Snippet?>(null) }
    fun run(text: String) { t.view.runText(text); t.view.focus() }
    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        items(snippets, { it.id }) { s -> Item(s.name, s.script.trim().lineSequence().first(), status == SessionStatus.CONNECTED) { if (s.variables.isEmpty()) run(s.script) else asking = s } }
        if (snippets.isEmpty()) item { Foot("No snippets yet. Add the commands you use often under Vault, Snippets.") }
    }
    Foot("Click a snippet to run it in this tab. Ctrl+Tab switches tabs, Ctrl+W closes one.")
    asking?.let { s -> FillSnippet(s, { asking = null }) { asking = null; run(it) } }
}

/** Asks for the values of a snippet such as "sudo systemctl restart {{SERVICE}}". */
@Composable private fun FillSnippet(s: Snippet, onClose: () -> Unit, run: (String) -> Unit) {
    val values = remember { mutableStateMapOf<String, String>() }; val names = remember { s.variables }; val first = remember { androidx.compose.ui.focus.FocusRequester() }
    val ok = { run(fill(s.script, values)) }
    Modal(s.name, onClose, onEnter = ok, focus = first, buttons = { Btn("Cancel", onClick = onClose); Btn("Run", kind = Kind.PRIMARY, onClick = ok) }) {
        names.forEachIndexed { i, n -> Field(values[n] ?: "", { values[n] = it }, n, focus = first.takeIf { i == 0 }, onEnter = ok) }
    }
}

@Composable private fun ColumnScope.ForwardSide(app: App, t: Tab) {
    val rules = Vault.state.collectAsState().value.forwards.filter { it.hostId == t.host.id }
    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        items(rules, { it.id }) { f -> Item(f.label.ifBlank { "Port ${f.localPort}" } + if (f.enabled) "" else " (off)", "localhost:${f.localPort} → ${f.remoteHost}:${f.remotePort}", f.enabled) }
        if (rules.isEmpty()) item { Foot("No port forwards for this host.") }
    }
    TextBtn("Edit port forwards", color = Ui.Dark.link, size = 13.sp) { app.show(Page.FORWARDS) }
    Foot("Rules that are on start when you connect. After a change, connect again.")
}
