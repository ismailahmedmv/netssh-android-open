package com.picad.netssh.terminal

import com.jediterm.core.util.TermSize
import com.jediterm.terminal.*
import com.jediterm.terminal.emulator.JediEmulator
import com.jediterm.terminal.model.JediTerminal
import com.jediterm.terminal.model.StyleState
import com.jediterm.terminal.model.TerminalTextBuffer
import com.jediterm.terminal.model.hyperlinks.HyperlinkFilter
import com.jediterm.terminal.model.hyperlinks.LinkInfo
import com.jediterm.terminal.model.hyperlinks.LinkResult
import com.jediterm.terminal.model.hyperlinks.LinkResultItem
import com.jediterm.terminal.ui.JediTermSearchComponent
import com.jediterm.terminal.ui.JediTermWidget
import com.jediterm.terminal.ui.TerminalAction
import com.jediterm.terminal.ui.TerminalPanel
import com.jediterm.terminal.ui.settings.SettingsProvider
import java.awt.*
import java.awt.event.InputEvent.*
import java.awt.event.KeyEvent
import java.awt.event.KeyEvent.*
import java.awt.event.MouseEvent
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import javax.accessibility.AccessibleContext
import javax.accessibility.AccessibleRole
import javax.swing.*
import javax.swing.plaf.basic.BasicMenuItemUI
import javax.swing.plaf.basic.BasicScrollBarUI

/** JediTerm's threads, as daemons, so a forgotten terminal can't keep the app running. */
private class Threads : TerminalExecutorServiceManager {
    private val count = AtomicInteger()
    private val factory = ThreadFactory { r -> Thread(r, "netssh-terminal-${count.incrementAndGet()}").apply { isDaemon = true } }
    private val single = ScheduledThreadPoolExecutor(1, factory, ThreadPoolExecutor.DiscardPolicy())
    private val many = Executors.newCachedThreadPool(factory)
    override fun getSingleThreadScheduledExecutor() = single
    override fun getUnboundedExecutorService() = many
    override fun shutdownWhenAllExecuted() { single.shutdown(); many.shutdown() }
}

/** The target of an OSC 8 link. It opens only through [Panel], with Ctrl. */
private class WebLink(val url: String) : LinkInfo({})

// JediTerm calls the create... functions from its constructor, so they may use only their parameters and mySettingsProvider.
internal class Widget(private val look: TerminalLook) : JediTermWidget(80, 24, look) {
    val panel get() = myTerminalPanel as Panel
    var findBar: FindBar? = null

    init { myTerminal.setUrlHyperlinkFilter(HyperlinkFilter { s -> webUrl(s)?.let { LinkResult(LinkResultItem(0, s.length, WebLink(it))) } }) }

    override fun createExecutorServiceManager(): TerminalExecutorServiceManager = Threads()
    override fun createDefaultStyle(): StyleState = (mySettingsProvider as TerminalLook).styles
    override fun createTerminalPanel(settingsProvider: SettingsProvider, styleState: StyleState, terminalTextBuffer: TerminalTextBuffer): TerminalPanel =
        Panel(settingsProvider as TerminalLook, styleState, terminalTextBuffer)

    override fun createTerminal(display: TerminalDisplay, textBuffer: TerminalTextBuffer, initialStyleState: StyleState): JediTerminal = Screen(display, textBuffer, initialStyleState)

    // A sequence JediTerm can't handle must not end the session.
    override fun createTerminalStarter(terminal: JediTerminal, connector: TtyConnector) =
        object : TerminalStarter(terminal, connector, TtyBasedArrayDataStream(connector), typeAheadManager, executorServiceManager) {
            override fun createEmulator(dataStream: TerminalDataStream, terminal: Terminal) = object : JediEmulator(dataStream, terminal) {
                override fun next() { try { super.next() } catch (_: RuntimeException) {} }
            }
        }

    override fun createSearchComponent(): JediTermSearchComponent = FindBar(look.theme) { panel.windowKey(it) }.also { findBar = it }
    override fun createScrollBar() = JScrollBar().apply { setUI(Bar(mySettingsProvider as TerminalLook) { myTerminalPanel }); preferredSize = Dimension(12, 0); unitIncrement = 1 }

    fun find() = actions.first().actionPerformed(null)
}

/** Keeps a remote program from resizing the window's terminal, or filling the memory: JediTerm really makes the lines of "insert 999999999 lines". */
private class Screen(display: TerminalDisplay, buffer: TerminalTextBuffer, styles: StyleState) : JediTerminal(display, buffer, styles) {
    private fun few(n: Int) = n.coerceIn(0, 1000)
    override fun resize(newTermSize: TermSize, origin: RequestOrigin) { if (origin == RequestOrigin.User) super.resize(newTermSize, origin) }
    override fun insertLines(count: Int) = super.insertLines(few(count))
    override fun deleteLines(count: Int) = super.deleteLines(few(count))
    override fun scrollDown(count: Int) = super.scrollDown(count.coerceIn(-1000, 1000))   // scrollUp comes here too
    override fun insertBlankCharacters(count: Int) = super.insertBlankCharacters(few(count))
    override fun deleteCharacters(count: Int) = super.deleteCharacters(few(count))
    override fun eraseCharacters(count: Int) = super.eraseCharacters(few(count))
    override fun cursorUp(countY: Int) = super.cursorUp(few(countY))
    override fun cursorDown(dY: Int) = super.cursorDown(few(dY))
    override fun cursorForward(dX: Int) = super.cursorForward(few(dX))
    override fun cursorBackward(dX: Int) = super.cursorBackward(few(dX))
    override fun linePositionAbsolute(y: Int) = super.linePositionAbsolute(y.coerceIn(1, terminalHeight))
    override fun cursorPosition(x: Int, y: Int) = super.cursorPosition(x, y.coerceIn(1, terminalHeight))
}

private class Bar(private val look: TerminalLook, private val terminal: () -> TerminalPanel) : BasicScrollBarUI() {
    private fun none() = JButton().apply { preferredSize = Dimension(0, 0); minimumSize = preferredSize; maximumSize = preferredSize }
    override fun createDecreaseButton(orientation: Int) = none()
    override fun createIncreaseButton(orientation: Int) = none()
    override fun paintTrack(g: Graphics, c: JComponent, r: Rectangle) {
        g.color = Color(look.theme.bg); g.fillRect(0, 0, c.width, c.height)
        val m = scrollbar.model; val lines = m.maximum - m.minimum
        g.color = Color(0xE0A800)
        if (lines > 0) terminal().findResult?.items?.forEach { g.fillRect(r.x + 2, r.y + (r.height.toLong() * it.start.y / lines).toInt(), r.width - 4, 2) }
    }
    override fun paintThumb(g: Graphics, c: JComponent, r: Rectangle) {
        val m = scrollbar.model
        if (m.extent >= m.maximum - m.minimum) return
        (g as Graphics2D).setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.color = mix(look.theme.bg, look.theme.fg, if (isDragging || isThumbRollover) 0.45 else 0.3)
        g.fillRoundRect(r.x + 3, r.y + 1, r.width - 6, r.height - 2, 6, 6)
    }
}

internal class Panel(private val look: TerminalLook, styles: StyleState, private val buffer: TerminalTextBuffer) : TerminalPanel(look, buffer, styles) {
    /** Cells of the web address under the mouse while Ctrl is down: [from] to [to] (not included), counted from the start of [row]. */
    private data class Hover(val url: String, val row: Int, val from: Int, val to: Int)

    var windowKeys: Set<KeyStroke> = emptySet()
    var onWindowKey: ((KeyStroke) -> Unit)? = null
    var openUrl: (String) -> Unit = {}
    var showFind: () -> Unit = {}
    private var hover: Hover? = null
    private var pressed: String? = null   // the link a Ctrl+click began on
    private var fallback: Font? = null

    // ---- Keys

    fun windowKey(e: KeyEvent): Boolean {
        val take = onWindowKey ?: return false
        val k = KeyStroke.getKeyStrokeForEvent(e)
        if (e.id != KEY_PRESSED || k !in windowKeys) return false
        take(k); return true
    }

    override fun processKeyEvent(e: KeyEvent) {
        if (e.keyCode == VK_CONTROL) hoverAt(mousePosition, e.id == KEY_PRESSED)
        if (e.id == KEY_PRESSED) {
            if (windowKey(e)) { e.consume(); return }
            val mods = e.modifiersEx and (CTRL_SHIFT or ALT_DOWN_MASK or ALT_GRAPH_DOWN_MASK)
            // Windows closes the window and opens its menu with these, if nobody consumes them.
            if (mods == ALT_DOWN_MASK && (e.keyCode == VK_F4 || e.keyCode == VK_SPACE)) return
            if (look.backspaceCtrlH && e.keyCode == VK_BACK_SPACE && mods and ALT_DOWN_MASK == 0) {
                terminalOutputStream?.sendBytes(byteArrayOf(if (mods == CTRL_DOWN_MASK) 0x7f else 0x08), true)
                verticalScrollModel.value = 0
                e.consume(); return
            }
        }
        super.processKeyEvent(e)
    }

    // ---- Copy, paste, menu

    override fun createCopyPasteHandler(): TerminalCopyPasteHandler = object : DefaultTerminalCopyPasteHandler() {
        override fun getContents(useSystemSelectionClipboardIfAvailable: Boolean) = super.getContents(useSystemSelectionClipboardIfAvailable)?.let(::cleanPaste)
    }

    // JediTerm's "Open as URL" would open any kind of address.
    override fun getActions(): List<TerminalAction> = super.getActions().filter { it.name != look.openUrlActionPresentation.name }
    private fun action(name: String) = actions.first { it.name == name }
    fun copy() { action("Copy").let { if (it.isEnabled(null)) it.actionPerformed(null) } }
    fun paste() { if (terminalOutputStream != null) action("Paste").actionPerformed(null) }

    internal fun menu(): JPopupMenu {
        val t = look.theme
        val menu = JPopupMenu().apply {
            isLightWeightPopupEnabled = false   // or Compose draws over it
            background = t.panel; border = BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(t.line), BorderFactory.createEmptyBorder(4, 0, 4, 0))
        }
        fun item(name: String, key: KeyStroke?, on: Boolean = true, act: () -> Unit) = menu.add(JMenuItem(name).apply {
            ui = object : BasicMenuItemUI() {
                override fun installDefaults() {
                    super.installDefaults()
                    selectionBackground = mix(t.bg, t.fg, 0.22); selectionForeground = t.ink
                    acceleratorForeground = mix(t.bg, t.ink.rgb, 0.65); acceleratorSelectionForeground = t.ink; disabledForeground = mix(t.bg, t.ink.rgb, 0.4)
                    acceleratorDelimiter = "+"; acceleratorFont = Font(Font.DIALOG, Font.PLAIN, 12)
                }
            }
            font = Font(Font.DIALOG, Font.PLAIN, 13); background = t.panel; foreground = t.ink; isBorderPainted = false
            border = BorderFactory.createEmptyBorder(5, 6, 5, 12)
            accelerator = key; isEnabled = on; addActionListener { act() }
        })
        fun item(name: String, on: Boolean = true) = action(name).let { a -> item(name, a.presentation.keyStrokes.firstOrNull(), on && a.isEnabled(null)) { a.actionPerformed(null) } }
        item("Copy"); item("Paste", terminalOutputStream != null); item("Select All")
        item("Find", look.findActionPresentation.keyStrokes.first()) { showFind() }
        item("Clear")
        return menu
    }

    // ---- Mouse and links

    override fun processMouseEvent(e: MouseEvent) {
        // The right button always opens the menu, also in programs that use the mouse, and they don't see it.
        if (SwingUtilities.isRightMouseButton(e)) {
            if (e.id == MouseEvent.MOUSE_RELEASED) { requestFocusInWindow(); menu().show(this, e.x, e.y) }
            return
        }
        if (e.id == MouseEvent.MOUSE_EXITED) hoverAt(null, false)
        if (e.button == MouseEvent.BUTTON1) when (e.id) {
            MouseEvent.MOUSE_PRESSED -> { pressed = if (e.isControlDown) linkAt(e.point)?.url else null; if (pressed != null) return }
            MouseEvent.MOUSE_RELEASED -> pressed?.let { if (e.isControlDown && linkAt(e.point)?.url == it) openUrl(it); return }
            MouseEvent.MOUSE_CLICKED -> if (pressed != null) return
        }
        super.processMouseEvent(e)
    }

    override fun processMouseMotionEvent(e: MouseEvent) {
        if (e.id == MouseEvent.MOUSE_DRAGGED && pressed != null && SwingUtilities.isLeftMouseButton(e)) return
        hoverAt(e.point, e.isControlDown)
        super.processMouseMotionEvent(e)
    }

    override fun getToolTipText(e: MouseEvent) = linkAt(e.point)?.let { "${it.url.take(200)}  (Ctrl+click to open)" }

    private fun hoverAt(p: Point?, ctrl: Boolean) {
        val now = if (ctrl && p != null) linkAt(p) else null
        if (now == hover) return
        hover = now; cursor = Cursor.getPredefinedCursor(if (now != null) Cursor.HAND_CURSOR else Cursor.DEFAULT_CURSOR); repaint()
    }

    private fun linkAt(p: Point): Hover? {
        val width = buffer.width
        val col = (p.x - insetX) / myCharSize.width; val row = p.y / myCharSize.height + myClientScrollOrigin
        if (p.x < insetX || p.y < 0 || col !in 0 until width) return null
        buffer.lock()
        try {
            if (row < -buffer.historyLinesCount || row >= buffer.height) return null
            ((buffer.getStyleAt(col, row) as? HyperlinkStyle)?.linkInfo as? WebLink)?.let { return Hover(it.url, row, col, col) }   // JediTerm underlines it
            // An address can go on over several screen lines.
            var first = row; while (row - first < 20 && first > -buffer.historyLinesCount && buffer.getLine(first - 1).isWrapped) first--
            val text = StringBuilder(); var r = first
            while (r < buffer.height && r - row < 20) { val l = buffer.getLine(r++); text.append(l.text.take(width).padEnd(width)); if (!l.isWrapped) break }
            return urlAt(text.toString().replace('\uE000', ' '), (row - first) * width + col)?.let { Hover(it.url, first, it.range.first, it.range.last + 1) }
        } finally { buffer.unlock() }
    }

    // ---- Paint

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val h = hover ?: return
        val width = buffer.width
        g.color = foreground
        for (line in h.from / width..(h.to - 1).coerceAtLeast(h.from) / width) {
            val a = maxOf(h.from, line * width) - line * width; val b = minOf(h.to, (line + 1) * width) - line * width
            val y = (h.row + line - myClientScrollOrigin + 1) * myCharSize.height - 2
            if (b > a) g.fillRect(insetX + a * myCharSize.width, y, (b - a) * myCharSize.width, 1)
        }
    }

    /** ClearType where the system uses it, else plain antialiasing. */
    override fun setupAntialiasing(graphics: Graphics) {
        val hint = (Toolkit.getDefaultToolkit().getDesktopProperty("awt.font.desktophints") as? Map<*, *>)?.get(RenderingHints.KEY_TEXT_ANTIALIASING)
        val smooth = hint?.takeIf { it.toString().contains("LCD", true) } ?: RenderingHints.VALUE_TEXT_ANTIALIAS_ON
        (graphics as Graphics2D).setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, smooth)
    }

    /** Java's own "Monospaced" can borrow signs from other fonts (Chinese, emoji), which a named font can't. */
    override fun getFontToDisplay(text: CharArray, start: Int, end: Int, style: TextStyle): Font {
        val font = super.getFontToDisplay(text, start, end, style)
        if ((start until end).all { text[it].code < 0x250 } || font.canDisplayUpTo(text, start, end) == -1) return font
        return fallback?.takeIf { it.size == font.size && it.style == font.style } ?: Font(Font.MONOSPACED, font.style, font.size).also { fallback = it }
    }

    // JediTerm has none. A screen reader gets the name, not the text.
    override fun getAccessibleContext(): AccessibleContext = accessibleContext ?: object : AccessibleJComponent() {
        override fun getAccessibleRole(): AccessibleRole = AccessibleRole.TEXT
    }.also { it.accessibleName = "Terminal"; accessibleContext = it }

    fun fontChanged() = reinitFontAndResize()
}
