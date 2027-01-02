@file:OptIn(ExperimentalComposeUiApi::class)
package com.picad.netssh.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.awtEventOrNull
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.asAwtTransferable
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.picad.netssh.*
import kotlinx.coroutines.launch
import java.awt.Cursor
import java.awt.Point
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.image.BufferedImage
import org.jetbrains.skia.Rect as SkRect
import org.jetbrains.skia.SamplingMode as Sampling

private val Back = Color(0xFF0B0F14); private val Watching = Color(0xFFB8F28A); private val Steering = Color(0xFFFFD08A); private val Busy = Color(0xFFE0A800)
private const val FULL_KEYS = "Ctrl+Alt+Enter"

/** The tab of a remote desktop: buttons, the picture, and a line that says who has the mouse. */
@Composable fun DesktopScreen(app: App, m: DesktopModel) {
    val focus = remember { FocusRequester() }; var menu by remember { mutableStateOf("") }; val covered = app.overlays.value > 0; var clicks by remember { mutableStateOf(0) }; var chord by remember { mutableStateOf(false) }
    // The picture always gets the keyboard back: from a button, a menu or a dialog. Those take it without a word.
    LaunchedEffect(covered, menu, m.state, m.control, app.fullScreen, app.picks, clicks) { if (!covered && menu.isEmpty()) focus.requestFocus() else m.letGo() }
    fun full(on: Boolean) { m.letGo(); app.fullScreen = on }
    Column(Modifier.fillMaxSize().background(Back).pointerInput(Unit) { awaitPointerEventScope { while (true) if (awaitPointerEvent(PointerEventPass.Final).type == PointerEventType.Release) clicks++ } }.onPreviewKeyEvent { e ->
        val enter = e.key == Key.Enter && e.isCtrlPressed && e.isAltPressed && !m.keys.altGr
        if (e.type == KeyEventType.KeyDown && enter && chord) return@onPreviewKeyEvent true   // held, so it repeats
        if (e.type == KeyEventType.KeyDown || e.type == KeyEventType.KeyUp) chord = e.type == KeyEventType.KeyDown && enter
        if (e.type != KeyEventType.KeyDown || !enter && !(e.key == Key.Escape && app.fullScreen && !m.ready && menu.isEmpty())) return@onPreviewKeyEvent false
        full(enter && !app.fullScreen); true
    }) {
        if (!app.fullScreen) {
            Row(Modifier.fillMaxWidth().height(50.dp).background(Ui.Dark.panel).padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                Tools(app, m, menu, { menu = it }); Spacer(Modifier.weight(1f)); Tool("Full screen", Icon.FULL) { full(true) }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(Ui.Dark.line))
        }
        Box(Modifier.weight(1f).fillMaxWidth(), Alignment.Center) {
            Picture(m, focus)
            if (m.exposed) Exposed(m, Modifier.align(Alignment.TopCenter).padding(top = if (app.fullScreen) 60.dp else 12.dp)) { clicks++ }
            when (m.state) {
                DesktopModel.State.OPEN -> {}
                DesktopModel.State.CONNECTING -> if (m.question == null) Txt("Connecting to ${m.host.title}…", color = Ui.Dark.soft)
                DesktopModel.State.ENDED -> Ended(app, m)
            }
            if (app.fullScreen) FullScreenBar(app, m, menu, { menu = it }, Modifier.align(Alignment.TopCenter), { clicks++ }) { full(false) }
        }
        if (!app.fullScreen) StatusLine(m)
    }
    m.question?.let { key(it) { DesktopLoginDialog(m, it) } }
}

// ---- Buttons

@Composable private fun Tool(text: String, icon: Icon? = null, more: Boolean = false, fill: Color = Ui.Dark.chosen, ink: Color = Ui.Dark.ink, bold: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    val s = source(); val hover by s.collectIsHoveredAsState(); val c = if (enabled) ink else Ui.Dark.muted
    Row(Modifier.height(34.dp).clip(R8).background(if (!enabled) Ui.Dark.item else if (hover) fill.copy(alpha = .8f) else fill).ring(s, color = Ui.Dark.link).clickable(s, null, enabled, role = Role.Button, onClick = onClick).padding(horizontal = 13.dp),
        Arrangement.spacedBy(7.dp), Alignment.CenterVertically) {
        if (icon != null) Glyph(icon, 14.dp, c); Txt(text, size = 13.sp, color = c, weight = if (bold) FontWeight.SemiBold else FontWeight.Normal, lines = 1); if (more) Glyph(Icon.CHEVRON, 12.dp, c)
    }
}

@Composable private fun Tools(app: App, m: DesktopModel, menu: String, open: (String) -> Unit) {
    val over = m.state == DesktopModel.State.ENDED; val name = m.host.title
    if (m.control) Tool("Back to view only", Icon.EYE, fill = Steering, ink = Color(0xFF2B1D05), bold = true, enabled = !over) { m.changeControl(false) }
    else Tool("Take control", Icon.POINTER, fill = Color(0xFF1F6F3A), ink = Color.White, bold = true, enabled = !over) { m.changeControl(true) }
    Box(Modifier.padding(horizontal = 4.dp).size(1.dp, 22.dp).background(Ui.Dark.line))
    @Composable fun Drop(text: String, id: String, enabled: Boolean, items: () -> List<MenuItem>) = Box {
        Tool(text, more = true, enabled = enabled) { open(id) }; if (menu == id) Menu(items()) { open("") }
    }
    Drop("Keys", "keys", m.ready) {
        listOf(MenuItem("Send Ctrl+Alt+Del") { m.client?.press(RfbKeys.DELETE, listOf(RfbKeys.CTRL, RfbKeys.ALT)) }, MenuItem("Send Alt+Tab") { m.client?.press(RfbKeys.TAB, listOf(RfbKeys.ALT)) },
            MenuItem("Send the Windows key") { m.client?.press(RfbKeys.SUPER) }, MenuItem("Send Print Screen") { m.client?.press(PRINT_SCREEN) })
    }
    val clipboard = LocalClipboard.current; val scope = rememberCoroutineScope(); val copy = copier(app)
    Drop("Clipboard", "clipboard", m.state == DesktopModel.State.OPEN) {
        listOf(MenuItem("Send my clipboard to $name", enabled = m.ready) { scope.launch {
            val text = runCatching { clipboard.getClipEntry()?.asAwtTransferable?.takeIf { it.isDataFlavorSupported(DataFlavor.stringFlavor) }?.getTransferData(DataFlavor.stringFlavor) as? String }
            if (text.isFailure) app.problem = "The clipboard is in use by another program. Try again."
            else if (text.getOrNull().isNullOrEmpty()) app.problem = "There is no text on the clipboard of this PC."
            else m.client?.sendClipboard(text.getOrThrow()!!)
        } }, MenuItem("Copy the desktop's text", enabled = m.copied != null) { m.copied?.let { copy(it) {} } })
    }
    Drop("Quality: ${m.quality.label}", "quality", !over) { RfbQuality.entries.map { q -> MenuItem(q.label, checked = q == m.quality) { m.quality = q } } }
}

/** Covers the top of the desktop, so it shrinks to a small handle when the mouse leaves it. [changed]: a button with the keyboard may be gone now. */
@Composable private fun FullScreenBar(app: App, m: DesktopModel, menu: String, open: (String) -> Unit, modifier: Modifier, changed: () -> Unit, exit: () -> Unit) {
    val s = source(); val hover by s.collectIsHoveredAsState(); var shown by remember { mutableStateOf(true) }; val keep = hover || menu.isNotEmpty() || m.state != DesktopModel.State.OPEN
    LaunchedEffect(keep) { if (keep) shown = true else { kotlinx.coroutines.delay(3_000); shown = false; changed() } }
    val shape = RoundedCornerShape(bottomStart = 10.dp, bottomEnd = 10.dp)
    Row(modifier.hoverable(s).pointerHoverIcon(PointerIcon.Default).clip(shape).background(Ui.Dark.panel).border(1.dp, Ui.Dark.line, shape).then(if (shown) Modifier.padding(8.dp) else Modifier.clickable(onClickLabel = "Show the buttons") { shown = true; changed() }.semantics { contentDescription = "Show the buttons" }.padding(horizontal = 28.dp, vertical = 2.dp)),
        Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        if (!shown) return@Row Glyph(Icon.CHEVRON, 12.dp, Ui.Dark.soft)
        Tools(app, m, menu, open); Tool("Exit full screen ($FULL_KEYS)", Icon.FULL, onClick = exit)
    }
}

@Composable private fun StatusLine(m: DesktopModel) {
    val name = m.host.title
    val (color, text) = when (m.state) {
        DesktopModel.State.CONNECTING -> Busy to "Connecting to $name…"; DesktopModel.State.ENDED -> Ui.idle to "Disconnected"
        DesktopModel.State.OPEN -> if (m.control) Steering to "In control: your mouse, scrolling and keys go to $name." else Watching to "View only: you are watching. Your mouse and keys are not sent."
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(Ui.Dark.line))
    Row(Modifier.fillMaxWidth().height(29.dp).background(Ui.Dark.panel).padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(color))
        Txt(text, Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }, 12.sp, Ui.Dark.soft, lines = 1)
        val size = m.size.takeIf { m.state == DesktopModel.State.OPEN }
        Txt(listOfNotNull("VNC over SSH", size?.let { "${it.first}×${it.second}" }, size?.let { m.delay }?.let { "$it ms" }, size?.let { "encrypted" }).joinToString(" · "), size = 12.sp, color = Ui.Dark.soft, lines = 1)
    }
}

// ---- The picture

/** Shows nothing, because the desktop's own pointer is drawn. Null without a display. */
private val noPointer by lazy { runCatching { PointerIcon(Toolkit.getDefaultToolkit().createCustomCursor(BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB), Point(0, 0), "none")) }.getOrNull() }

@Composable private fun Picture(m: DesktopModel, focus: FocusRequester) {
    var mouse by remember { mutableStateOf<Offset?>(null) }; val front by rememberUpdatedState(LocalWindowInfo.current.isWindowFocused)
    val hidden = m.ready && m.cursor != null && mouse?.let { !m.beside(it.x, it.y) } == true
    Box(Modifier.fillMaxSize().onSizeChanged { m.place.setView(it.width.toFloat(), it.height.toFloat()) }.semantics { contentDescription = "Desktop of ${m.host.title}" }
        .focusRequester(focus).onFocusChanged { if (!it.isFocused) m.letGo() }
        .onPreviewKeyEvent { e -> m.ready.also { if (it) e.awtEventOrNull?.let(m.keys::event) } }.focusable()
        .pointerHoverIcon(if (hidden) noPointer ?: PointerIcon.Default else PointerIcon.Default)
        .pointerInput(m) { var right = 0f; var down = 0f; awaitPointerEventScope { while (true) {
            val e = awaitPointerEvent(); val c = e.changes.firstOrNull() ?: continue; val at = c.position; if (m.ready) e.awtEventOrNull?.let(m.keys::check)
            mouse = at.takeIf { e.type != PointerEventType.Exit }
            if (e.type == PointerEventType.Press) focus.requestFocus()
            else if (!front && e.type != PointerEventType.Release) continue   // another window is in use, and the mouse only passes
            when (e.type) {
                PointerEventType.Press, PointerEventType.Move, PointerEventType.Release, PointerEventType.Enter ->
                    m.mouse(at.x, at.y, (if (e.buttons.isPrimaryPressed) 1 else 0) or (if (e.buttons.isTertiaryPressed) 2 else 0) or if (e.buttons.isSecondaryPressed) 4 else 0)
                PointerEventType.Scroll -> {
                    // Shift turns the wheel sideways here. In control the desktop gets the Shift key itself and does that, or not.
                    val d = c.scrollDelta; val turned = m.keys.shift && d.y == 0f
                    right += if (turned) 0f else d.x; down += if (turned) d.x else d.y; val r = right.toInt(); val n = down.toInt(); right -= r; down -= n   // a touchpad gives parts of a notch
                    if (r != 0 || n != 0) m.wheel(at.x, at.y, n, r)
                }
                else -> {}
            }
            e.changes.forEach { it.consume() }
        } } }
        .clipToBounds().drawBehind { m.picture.version; m.size ?: return@drawBehind
            m.place.setView(size.width, size.height); val k = m.place.scale; val left = kotlin.math.round(m.place.left); val top = kotlin.math.round(m.place.top)
            drawIntoCanvas { canvas ->
                val c = canvas.nativeCanvas; m.picture.draw(c, left, top, k)
                val p = m.cursor ?: return@drawIntoCanvas   // a server that draws the pointer into the picture sends none
                val at = mouse?.takeIf { m.ready } ?: m.pointer?.let { Offset(left + it.first * k, top + it.second * k) } ?: return@drawIntoCanvas
                val s = (k / density).coerceIn(.75f, 2f) * density; val w = p.image.width.toFloat(); val h = p.image.height.toFloat(); val x = at.x - p.hotX * s; val y = at.y - p.hotY * s
                c.drawImageRect(p.image, SkRect.makeWH(w, h), SkRect.makeXYWH(x, y, w * s, h * s), Sampling.LINEAR, null, true)
            }
        })
}

@Composable private fun Panel(modifier: Modifier, width: Int, content: @Composable ColumnScope.() -> Unit) =
    Column(modifier.padding(horizontal = 16.dp).widthIn(max = width.dp).clip(R12).background(Ui.Dark.item).border(1.dp, Ui.Dark.line, R12).pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } } }.pointerHoverIcon(PointerIcon.Default)
        .padding(horizontal = 20.dp, vertical = 16.dp), Arrangement.spacedBy(10.dp), content = content)

@Composable private fun Ended(app: App, m: DesktopModel) = Panel(Modifier, 460) {
    Txt(if (m.seen) "Connection lost" else "Couldn't open the desktop", Modifier.semantics { heading() }, 16.sp, Ui.Dark.ink, FontWeight.SemiBold)
    Txt(m.problem, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, 13.sp, Ui.Dark.soft, lineHeight = 20.sp)
    Row(Modifier.padding(top = 4.dp), Arrangement.spacedBy(8.dp)) {
        Tool("Reconnect", fill = Ui.accent, ink = Color.White, bold = true) { m.reconnect() }
        Vault.state.collectAsState().value.hosts.firstOrNull { it.id == m.host.id }?.let { h -> Tool("Edit Host") { app.editing = h; app.edited = { m.reconnect() } } }
        Tool("Close") { m.onClose() }
    }
}

@Composable private fun Exposed(m: DesktopModel, modifier: Modifier, done: () -> Unit) = Panel(modifier, 620) {
    Txt("Anyone on the internet can reach this desktop without SSH", Modifier.semantics { heading() }, 14.sp, Steering, FontWeight.SemiBold)
    Txt("Make the VNC server on ${m.host.title} listen on localhost only, or close its port in the firewall. NET SSH itself always goes through SSH.", size = 13.sp, color = Ui.Dark.soft, lineHeight = 20.sp)
    Tool("OK") { m.exposed = false; done() }
}

/** Asks for the desktop's own password. Saved only when the box is ticked, and only after it worked. */
@Composable private fun DesktopLoginDialog(m: DesktopModel, q: DesktopQuestion) {
    val first = remember { FocusRequester() }; val mac = q.from.wantsUser
    var user by remember { mutableStateOf(q.user) }; var password by remember { mutableStateOf("") }; var keep by remember { mutableStateOf(false) }
    val complete = password.isNotEmpty() && (!mac || user.isNotBlank())
    fun connect() { if (complete) m.reply(DesktopAnswer(RfbLogin(if (mac) user.trim() else "", password), keep)) }
    Modal(if (mac) "Sign in to the desktop of ${m.host.title}" else "Password for the desktop of ${m.host.title}", m.onClose, onEnter = ::connect, focus = first,
        buttons = { Btn("Cancel", onClick = m.onClose); Btn("Connect", kind = Kind.PRIMARY, enabled = complete, onClick = ::connect) }) {
        if (q.from.refused) Problem("The desktop didn't accept that password. Try again.")
        else Hint((if (mac) "Use an account on that Mac." else "This is the password of the remote desktop itself. It can be different from your SSH password.") + " The desktop answers on port ${q.from.port} of the server.")
        if (mac) Field(user, { user = it }, "Username", onEnter = ::connect)
        Field(password, { password = it }, if (mac) "Password" else "Desktop password", password = true, focus = first, onEnter = ::connect)
        Check("Remember the password on this PC", keep) { keep = it }
        Hint("If you tick this, the password is encrypted with your Windows account. It is not synced to your other devices.", size = 12.sp)
    }
}
