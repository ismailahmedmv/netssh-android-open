package com.picad.netssh.desktop

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.defaultScrollbarStyle
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties

// The small set of controls that every screen uses.

internal val R8 = RoundedCornerShape(8.dp)
internal val R12 = RoundedCornerShape(12.dp)

@Composable internal fun source() = remember { MutableInteractionSource() }
/** Shows where the keyboard is. */
@Composable internal fun Modifier.ring(on: MutableInteractionSource, shape: RoundedCornerShape = R8, color: Color = Ui.accent): Modifier {
    val focused by on.collectIsFocusedAsState()
    return if (focused) border(2.dp, color, shape) else this
}

// ---- Buttons

/** [DANGER_LINE]: like PLAIN, but red. */
enum class Kind(val filled: Boolean) { PLAIN(false), PRIMARY(true), DANGER(true), DANGER_LINE(false) }

@Composable fun Btn(text: String, modifier: Modifier = Modifier, kind: Kind = Kind.PLAIN, icon: Icon? = null, enabled: Boolean = true, height: Dp = 36.dp, onClick: () -> Unit) {
    val s = source(); val hover by s.collectIsHoveredAsState()
    val fill = when (kind) { Kind.PRIMARY -> if (hover && enabled) Ui.accentDark else Ui.accent; Kind.DANGER -> Ui.danger; else -> if (hover && enabled) Ui.hover else Ui.card }
    val red = kind == Kind.DANGER_LINE; val ink = if (kind.filled) Color.White else if (red) Ui.danger else Ui.ink
    Row(modifier.height(height).clip(R8).background(if (enabled || !kind.filled) fill else fill.copy(alpha = .45f)).then(if (kind.filled) Modifier else Modifier.border(1.dp, if (red) Ui.danger else Ui.edge, R8))
        .ring(s, color = if (kind.filled) Ui.ink else Ui.accent).clickable(s, null, enabled, role = Role.Button, onClick = onClick).padding(horizontal = if (kind.filled) 16.dp else 14.dp),
        Arrangement.spacedBy(7.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
        if (icon != null) Glyph(icon, 14.dp, ink.copy(alpha = if (enabled) 1f else .5f))
        Txt(text, size = 13.sp, color = if (enabled || kind.filled) ink else Ui.idle, weight = if (kind == Kind.PLAIN) FontWeight.Normal else FontWeight.SemiBold, lines = 1)
    }
}

/** A button that looks like a link. */
@Composable fun TextBtn(text: String, modifier: Modifier = Modifier, color: Color = Ui.accent, size: TextUnit = 14.sp, weight: FontWeight = FontWeight.SemiBold, enabled: Boolean = true, onClick: () -> Unit) {
    val s = source(); val hover by s.collectIsHoveredAsState()
    Txt(text, modifier.clip(RoundedCornerShape(4.dp)).ring(s, RoundedCornerShape(4.dp)).clickable(s, null, enabled, role = Role.Button, onClick = onClick).padding(horizontal = 4.dp, vertical = 2.dp),
        size, color.copy(alpha = if (!enabled) .45f else if (hover) .75f else 1f), weight, lines = 1)
}

/** [label] is for screen readers. */
@Composable fun IconBtn(icon: Icon, label: String, modifier: Modifier = Modifier, dark: Boolean = false, color: Color = if (dark) Ui.Dark.soft else Ui.soft, enabled: Boolean = true, size: Dp = 32.dp, glyph: Dp = 16.dp, onClick: () -> Unit) {
    val s = source(); val hover by s.collectIsHoveredAsState()
    Box(modifier.size(size).clip(R8).background(if (hover && enabled) (if (dark) Ui.Dark.chosen else Ui.press) else Color.Transparent).ring(s, color = if (dark) Ui.Dark.link else Ui.accent)
        .clickable(s, null, enabled, role = Role.Button, onClick = onClick).semantics { contentDescription = label }, Alignment.Center) { Glyph(icon, glyph, color.copy(alpha = if (enabled) 1f else .4f)) }
}

/** The switch of the Sync screen, as a whole row. */
@Composable fun SwitchRow(text: String, on: Boolean, hint: String? = null, enabled: Boolean = true, pad: Dp = 12.dp, set: (Boolean) -> Unit) {
    val s = source()
    Row(Modifier.fillMaxWidth().toggleable(on, s, null, enabled, Role.Switch, set).padding(vertical = pad), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) { Txt(text); if (hint != null) Txt(hint, Modifier.padding(top = 3.dp), 12.sp, Ui.muted) }
        Knob(on, s, Modifier.padding(start = 16.dp))
    }
}
@Composable private fun Knob(on: Boolean, s: MutableInteractionSource, modifier: Modifier = Modifier) = Box(modifier.ring(s, RoundedCornerShape(11.dp), Ui.ink).size(40.dp, 22.dp).clip(CircleShape).background(if (on) Ui.accent else Ui.idle).padding(3.dp), if (on) Alignment.CenterEnd else Alignment.CenterStart) {
    Box(Modifier.size(16.dp).clip(CircleShape).background(Color.White))
}

/** The switch alone, for a row of a list. [label] is for screen readers. */
@Composable fun Switch(on: Boolean, label: String, set: (Boolean) -> Unit) {
    val s = source()
    Knob(on, s, Modifier.toggleable(on, s, null, role = Role.Switch, onValueChange = set).semantics { contentDescription = label })
}

/** A box to tick. */
@Composable fun Check(text: String, on: Boolean, enabled: Boolean = true, set: (Boolean) -> Unit) {
    val s = source()
    Row(Modifier.ring(s).toggleable(on, s, null, enabled, Role.Checkbox, set).padding(4.dp), Arrangement.spacedBy(9.dp), Alignment.CenterVertically) {
        Box(Modifier.size(18.dp).clip(RoundedCornerShape(4.dp)).background(if (on) Ui.accent else Ui.card).border(1.dp, if (on) Ui.accent else Ui.idle, RoundedCornerShape(4.dp)), Alignment.Center) { if (on) Glyph(Icon.CHECK, 13.dp, Color.White, 3f) }
        Txt(text, size = 13.sp)
    }
}

// ---- Fields

@Composable fun Label(text: String) = Txt(text, Modifier.padding(bottom = 6.dp), 13.sp, Ui.soft, FontWeight.Medium)

/** A text field with its label above it. [problem] is shown under it in red. More than one of [rows] makes it a text area. */
@Composable fun Field(value: String, set: (String) -> Unit, label: String?, modifier: Modifier = Modifier, placeholder: String = "", password: Boolean = false, mono: Boolean = false, rows: Int = 1,
    problem: String? = null, enabled: Boolean = true, focus: FocusRequester? = null, icon: Icon? = null, height: Dp = 38.dp, onEnter: (() -> Unit)? = null) = Column(modifier) {
    if (label != null) Label(label)
    val s = source(); var focused by remember { mutableStateOf(false) }; val keyboard = LocalFocusManager.current   // the source misses the focus that a dialog gives before the field listens to it
    // As in other Windows programs, all of a field is selected when it is first reached with the keyboard, so typing replaces it.
    var edit by remember { mutableStateOf(TextFieldValue(value, TextRange(0, if (rows == 1) value.length else 0))) }
    val shown = if (edit.text != value) TextFieldValue(value, TextRange(value.length)) else if (focused) edit else TextFieldValue(value)
    BasicTextField(shown, { edit = it; if (it.text != value) set(it.text) }, Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused }.then(if (focus != null) Modifier.focusRequester(focus) else Modifier)
        .then(if (onEnter != null && rows == 1) Modifier.onPreviewKeyEvent { e -> (e.key == Key.Enter || e.key == Key.NumPadEnter).also { if (it && e.type == KeyEventType.KeyDown) onEnter() } } else Modifier)
        .then(if (rows > 1) Modifier.onPreviewKeyEvent { e -> (e.key == Key.Tab && !e.isCtrlPressed).also { if (it && e.type == KeyEventType.KeyDown) keyboard.moveFocus(if (e.isShiftPressed) FocusDirection.Previous else FocusDirection.Next) } } else Modifier)   // Tab leaves a text area too
        .semantics { (label ?: placeholder).let { if (it.isNotEmpty()) contentDescription = it }; if (problem != null) error(problem) },
        enabled = enabled, textStyle = style(if (rows > 1 || height < 38.dp) 13.sp else 14.sp, if (enabled) Ui.ink else Ui.muted, mono = mono), singleLine = rows == 1, minLines = rows, maxLines = rows,
        visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None, interactionSource = s, cursorBrush = SolidColor(Ui.ink)) { inner ->
        Row(Modifier.clip(R8).background(if (enabled) Ui.card else Ui.page).border(if (focused) 2.dp else 1.dp, if (problem != null) Ui.danger else if (focused) Ui.accent else Ui.edge, R8)
            .then(if (rows == 1) Modifier.height(height) else Modifier).padding(horizontal = 12.dp, vertical = if (rows == 1) 0.dp else 9.dp),
            Arrangement.spacedBy(8.dp), if (rows == 1) Alignment.CenterVertically else Alignment.Top) {
            if (icon != null) Glyph(icon, 14.dp, Ui.muted)
            Box(Modifier.weight(1f)) { if (value.isEmpty()) Txt(placeholder, size = if (rows > 1 || height < 38.dp) 13.sp else 14.sp, color = Ui.muted, mono = mono, lines = if (rows == 1) 1 else rows); inner() }
        }
    }
    if (problem != null) Problem(problem, Modifier.padding(top = 5.dp))
}

/** One choice out of [options], each a value and its text. */
@Composable fun <T> Picker(value: T, options: List<Pair<T, String>>, label: String?, modifier: Modifier = Modifier, enabled: Boolean = true, set: (T) -> Unit) = Column(modifier) {
    if (label != null) Label(label)
    var open by remember { mutableStateOf(false) }; var width by remember { mutableStateOf(0) }; val s = source()
    val text = options.firstOrNull { it.first == value }?.second ?: ""
    Box(Modifier.onSizeChanged { width = it.width }) {
        Row(Modifier.fillMaxWidth().height(38.dp).clip(R8).background(if (enabled) Ui.card else Ui.page).border(1.dp, Ui.edge, R8).ring(s).clickable(s, null, enabled, role = Role.DropdownList) { open = true }
            .semantics { if (label != null) contentDescription = "$label: $text" }.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Txt(text, Modifier.weight(1f), color = if (enabled) Ui.ink else Ui.muted, lines = 1); Glyph(Icon.CHEVRON, 14.dp, Ui.muted)
        }
        if (open) Menu(options.map { (v, t) -> MenuItem(t, checked = v == value) { set(v) } }, null, with(LocalDensity.current) { width.toDp() }) { open = false }
    }
}

/** An error in a dialog or a page. */
@Composable fun Problem(text: String, modifier: Modifier = Modifier, dark: Boolean = false) = Txt(text, modifier, 13.sp, if (dark) Ui.Dark.danger else Ui.danger, lineHeight = 19.sp)
@Composable fun Hint(text: String, modifier: Modifier = Modifier, size: TextUnit = 13.sp) = Txt(text, modifier, size, Ui.body, lineHeight = (size.value * 1.5f).sp)

// ---- Menus

class MenuItem(val text: String, val danger: Boolean = false, val enabled: Boolean = true, val checked: Boolean? = null, val onClick: () -> Unit)

/** Opens at [at] inside its parent, or below the parent when null. It always stays inside the window, and never flips to the left: the terminal would cover it there. */
@Composable fun Menu(items: List<MenuItem>, at: IntOffset? = null, minWidth: Dp = 190.dp, onClose: () -> Unit) {
    var on by remember { mutableStateOf(items.indexOfFirst { it.checked == true }) }
    fun step(by: Int) { if (items.any { it.enabled }) { var i = on; do i = Math.floorMod(if (i < 0 && by < 0) items.size - 1 else i + by, items.size) while (!items[i].enabled); on = i } }
    fun pick(i: Int) { onClose(); items[i].onClick() }
    val place = remember(at) { object : PopupPositionProvider {
        override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
            val x = anchorBounds.left + (at?.x ?: 0); val y = if (at != null) anchorBounds.top + at.y else anchorBounds.bottom + 4
            val up = if (at != null) y - popupContentSize.height else anchorBounds.top - popupContentSize.height - 4
            return IntOffset(x.coerceAtMost(windowSize.width - popupContentSize.width).coerceAtLeast(0), if (y + popupContentSize.height <= windowSize.height) y else up.coerceAtLeast(0))
        }
    } }
    val focus = remember { FocusRequester() }; val scroll = rememberScrollState()
    Popup(place, onClose, PopupProperties(focusable = true), onPreviewKeyEvent = { e ->
        val down = e.type == KeyEventType.KeyDown
        when (e.key) {
            Key.DirectionDown -> { if (down) step(1); true }
            Key.DirectionUp -> { if (down) step(-1); true }
            Key.Enter, Key.NumPadEnter, Key.Spacebar -> { if (down && on >= 0) pick(on); true }
            Key.Escape -> { if (down) onClose(); true }
            else -> false
        }
    }) {
        Column(Modifier.padding(6.dp).shadow(8.dp, R8).background(Ui.card, R8).border(1.dp, Ui.edge, R8).width(IntrinsicSize.Max).widthIn(min = minWidth, max = 420.dp).heightIn(max = 360.dp)
            .verticalScroll(scroll).padding(vertical = 5.dp).focusRequester(focus)) {
            items.forEachIndexed { i, item ->
                val s = source(); val hover by s.collectIsHoveredAsState()
                LaunchedEffect(hover) { if (hover && item.enabled) on = i }
                Row(Modifier.fillMaxWidth().background(if (i == on) Ui.chosen else Color.Transparent).hoverable(s).clickable(s, null, item.enabled, role = Role.Button) { pick(i) }.padding(horizontal = 12.dp, vertical = 8.dp),
                    Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                    if (item.checked != null) Box(Modifier.size(14.dp)) { if (item.checked) Glyph(Icon.CHECK, 14.dp, Ui.accent) }
                    Txt(item.text, size = 13.sp, color = if (!item.enabled) Ui.idle else if (item.danger) Ui.danger else Ui.ink, lines = 1)
                }
            }
        }
    }
}

/** Calls [open] with the place of a right click inside this element. */
fun Modifier.onRightClick(open: (IntOffset) -> Unit) = pointerInput(open) {
    awaitEachGesture {
        val e = awaitPointerEvent(PointerEventPass.Main)
        if (e.type == PointerEventType.Press && e.buttons.isSecondaryPressed) { val c = e.changes.first(); c.consume(); open(IntOffset(c.position.x.toInt(), c.position.y.toInt())) }
    }
}

// ---- Dialogs

/** Something is drawn over the window: the terminal, a Swing view that would cover it, is shown as a still picture meanwhile. */
val LocalOverlays = staticCompositionLocalOf { mutableStateOf(0) }

/** A dialog in the window. Esc calls [onClose]; Enter calls [onEnter], unless a text area or a button has the keyboard. [focus] is the field to start in. */
@Composable fun Modal(title: String, onClose: () -> Unit, width: Dp = 460.dp, onEnter: (() -> Unit)? = null, focus: FocusRequester? = null, buttons: @Composable RowScope.() -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val overlays = LocalOverlays.current
    DisposableEffect(Unit) { overlays.value++; onDispose { overlays.value-- } }
    Dialog(onClose, DialogProperties(dismissOnClickOutside = false, usePlatformDefaultWidth = false, scrimColor = Color(0x66101820))) {
        val scroll = rememberScrollState(); val self = remember { FocusRequester() }
        Column(Modifier.padding(24.dp).width(width).shadow(18.dp, R12).background(Ui.card, R12).border(1.dp, Ui.line, R12)
            .onKeyEvent { e -> (onEnter != null && (e.key == Key.Enter || e.key == Key.NumPadEnter)).also { if (it && e.type == KeyEventType.KeyDown) onEnter!!() } }
            .focusRequester(self).focusable()) {
            Txt(title, Modifier.padding(start = 24.dp, end = 24.dp, top = 22.dp).semantics { heading() }, 18.sp, weight = FontWeight.SemiBold)
            Box(Modifier.weight(1f, false).padding(top = 14.dp)) {
                Column(Modifier.verticalScroll(scroll).padding(start = 24.dp, end = 24.dp, bottom = 4.dp), Arrangement.spacedBy(14.dp), content = content)
                VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.matchParentSize().wrapContentWidth(Alignment.End))
            }
            Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 18.dp, bottom = 20.dp), Arrangement.spacedBy(10.dp, Alignment.End), Alignment.CenterVertically, buttons)
        }
        LaunchedEffect(Unit) { (focus ?: self).requestFocus() }   // after the content, or the field misses it and shows no ring
    }
}

/** A question with one [action], or a message when [onOk] is null. */
@Composable fun Confirm(title: String, text: String, action: String = "OK", danger: Boolean = false, cancel: String = "Cancel", onClose: () -> Unit, onOk: (() -> Unit)? = null) {
    val ok = { onClose(); onOk?.invoke(); Unit }
    Modal(title, onClose, 420.dp, ok, buttons = {
        if (onOk != null) Btn(cancel, onClick = onClose)
        Btn(action, kind = if (danger) Kind.DANGER else Kind.PRIMARY, onClick = ok)
    }) { Hint(text) }
}

// ---- Pages

/** The page's title, and its buttons at the right. */
@Composable fun PageTitle(title: String, tools: @Composable RowScope.() -> Unit = {}) = Row(Modifier.fillMaxWidth().heightIn(min = 38.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
    Txt(title, Modifier.semantics { heading() }, 28.sp, weight = FontWeight.SemiBold, lines = 1); Spacer(Modifier.weight(1f)); tools()
}
@Composable fun SectionTitle(text: String, modifier: Modifier = Modifier) = androidx.compose.foundation.text.BasicText(text.uppercase(), modifier, style(12.sp, Ui.muted, FontWeight.SemiBold).copy(letterSpacing = .06.em))

/** White rounded box. */
@Composable fun Card(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) = Column(modifier.clip(R12).background(Ui.card).border(1.dp, Ui.line, R12), content = content)
@Composable fun Rule() = Box(Modifier.fillMaxWidth().height(1.dp).background(Ui.rule))

/** A scrolling list in a white box. The box is as tall as its rows, up to the room there is. */
@Composable fun ListCard(modifier: Modifier = Modifier, state: LazyListState = rememberLazyListState(), content: LazyListScope.() -> Unit) = Box(modifier.clip(R12).background(Ui.card).border(1.dp, Ui.line, R12)) {
    LazyColumn(Modifier.fillMaxWidth(), state, content = content)
    if (state.canScrollForward || state.canScrollBackward) Box(Modifier.matchParentSize().padding(vertical = 4.dp)) {
        VerticalScrollbar(rememberScrollbarAdapter(state), Modifier.align(Alignment.CenterEnd).fillMaxHeight(), style = defaultScrollbarStyle())
    }
}

/** One row of a [ListCard]: a dark or light tile, two lines of text, and whatever goes at the right. */
@Composable fun ListRow(title: String, detail: String, icon: Icon, onClick: (() -> Unit)? = null, menu: List<MenuItem> = emptyList(), last: Boolean = false, trailing: @Composable RowScope.() -> Unit = {}) {
    val s = source(); val hover by s.collectIsHoveredAsState(); var at by remember { mutableStateOf<IntOffset?>(null) }
    Column(Modifier.background(if (hover) Ui.hover else Ui.card).hoverable(s).then(if (menu.isNotEmpty()) Modifier.onRightClick { at = it } else Modifier)) {
        Row(Modifier.fillMaxWidth().ring(s).then(if (onClick != null) Modifier.clickable(s, null, role = Role.Button, onClick = onClick) else Modifier).padding(horizontal = 16.dp, vertical = 12.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
            Box(Modifier.size(36.dp).clip(RoundedCornerShape(9.dp)).background(Ui.chosen), Alignment.Center) { Glyph(icon, 17.dp, Ui.accent) }
            Column(Modifier.weight(1f)) { Txt(title, weight = FontWeight.SemiBold, lines = 1); Txt(detail, Modifier.padding(top = 2.dp), 12.sp, Ui.muted, mono = true, lines = 1) }
            trailing()
        }
        if (!last) Rule()
        at?.let { Menu(menu, it) { at = null } }
    }
}

/** What an empty page says. */
@Composable fun Empty(title: String, text: String, modifier: Modifier = Modifier) = Column(modifier.fillMaxWidth().clip(R12).background(Ui.card).border(1.dp, Ui.line, R12).padding(40.dp), Arrangement.spacedBy(6.dp), Alignment.CenterHorizontally) {
    Txt(title, size = 16.sp, weight = FontWeight.SemiBold); Txt(text, size = 13.sp, color = Ui.muted)
}
