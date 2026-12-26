package com.picad.netssh.terminal

import com.picad.netssh.Settings
import com.picad.netssh.SshSession
import com.picad.netssh.Theme
import com.picad.netssh.themeNamed
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.awt.BorderLayout
import java.awt.Color
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.HierarchyEvent
import java.awt.event.InputEvent.CTRL_DOWN_MASK
import java.awt.event.KeyEvent.*
import javax.swing.*
import kotlin.concurrent.thread

/**
 * One terminal. Make it on the Swing event thread (Compose's UI thread is the same one); the functions may be called from any thread.
 * The link starts when [component] is first shown with its real size. The link belongs to the view: [dispose], or the end of its output, closes it.
 */
class TerminalView(link: TerminalLink, theme: Theme = themeNamed("Default"), fontSize: Int = 13, backspaceCtrlH: Boolean = false, openUrl: (String) -> Unit = ::openInBrowser) {
    constructor(session: SshSession, settings: Settings) : this(SshLink(session), themeNamed(settings.theme), settings.fontSize, settings.backspaceCtrlH)

    init { check(SwingUtilities.isEventDispatchThread()) { "TerminalView must be made on the event thread" } }

    private val look = TerminalLook(theme, fontSize, backspaceCtrlH)
    internal val widget = Widget(look)
    internal val panel = widget.panel
    private val titleFlow = MutableStateFlow(""); private val columnsFlow = MutableStateFlow(80); private val rowsFlow = MutableStateFlow(24)
    private val connector = LinkConnector(link) { columnsFlow.value = it.columns; rowsFlow.value = it.rows }
    private var attached = false; private var disposed = false

    /** Title set by the remote program, cleaned, or "" if none. */
    val title: StateFlow<String> = titleFlow.asStateFlow()
    val columns: StateFlow<Int> = columnsFlow.asStateFlow()
    val rows: StateFlow<Int> = rowsFlow.asStateFlow()

    /** Put this in the window. */
    val component: JComponent = object : JPanel(BorderLayout()) {
        override fun requestFocusInWindow() = panel.requestFocusInWindow()
        override fun requestFocus() = panel.requestFocus()
    }

    /**
     * Shortcuts that belong to the window, not the shell. They go to [onWindowKey]; while that is null they go to the shell as usual.
     * Ctrl+W is here because it closes the tab in the approved design. Shells use it to delete a word (Alt+Backspace also does that) and vim
     * for its panes, so ask before closing a connected tab, or take it out of this set. Use both on the event thread.
     */
    var windowKeys: Set<KeyStroke> by panel::windowKeys
    var onWindowKey: ((KeyStroke) -> Unit)? by panel::onWindowKey

    // Compose may give the view a few sizes while it lays out, so wait until the size rests.
    private val settle = Timer(80) { attach() }.apply { isRepeats = false }

    init {
        windowKeys = DEFAULT_WINDOW_KEYS
        panel.openUrl = openUrl; panel.showFind = ::find
        widget.border = null
        component.border = BorderFactory.createEmptyBorder(6, 6, 6, 0)
        component.background = Color(theme.bg)
        component.add(widget)
        ToolTipManager.sharedInstance().let { it.registerComponent(panel); it.isLightWeightPopupEnabled = false }
        widget.terminal.addApplicationTitleListener { titleFlow.value = cleanTitle(it) }
        panel.addComponentListener(object : ComponentAdapter() { override fun componentResized(e: ComponentEvent) = later() })
        panel.addHierarchyListener { if (it.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && panel.isShowing) later() }
    }

    private fun later() { if (!attached && !disposed) settle.restart() }
    private fun attach() {
        if (attached || disposed || !panel.isShowing || panel.terminalSizeFromComponent == null) return
        attached = true
        widget.setTtyConnector(connector)   // JediTerm then sends the size, which starts the link
        widget.start()
    }

    private fun onEdt(f: () -> Unit) { if (SwingUtilities.isEventDispatchThread()) f() else SwingUtilities.invokeLater(f) }

    /** Types [text] and Enter, as a snippet does. Does nothing before the link has started. */
    fun runText(text: String) = onEdt { panel.terminalOutputStream?.sendString(typed(text), true) }
    fun setTheme(theme: Theme) = onEdt {
        look.theme = theme; component.background = Color(theme.bg); widget.findBar?.style(theme)
        component.repaint(); widget.repaint(); panel.repaint()
    }
    /** 11 to 20. The columns and rows follow. */
    fun setFontSize(size: Int) = onEdt { look.size = size; panel.fontChanged(); panel.repaint() }
    fun setBackspaceCtrlH(on: Boolean) { look.backspaceCtrlH = on }
    fun copy() = onEdt { panel.copy() }
    fun paste() = onEdt { panel.paste() }
    fun selectAll() = onEdt { panel.selectAll(); panel.repaint() }
    fun find() = onEdt { widget.find() }
    fun clear() = onEdt { panel.clearBuffer() }
    fun focus() = onEdt { panel.requestFocusInWindow() }

    /** Closes the link and stops the threads and timers. The view can't be used again. */
    fun dispose() = onEdt {
        if (disposed) return@onEdt
        disposed = true; settle.stop()
        ToolTipManager.sharedInstance().unregisterComponent(panel)
        // Its own thread: closing may wait for the network, and it is what frees a thread stuck in a write.
        thread(isDaemon = true, name = "netssh-terminal-close") { connector.close() }
        widget.close()
    }

    companion object {
        val DEFAULT_WINDOW_KEYS: Set<KeyStroke> = setOf(
            KeyStroke.getKeyStroke(VK_TAB, CTRL_DOWN_MASK), KeyStroke.getKeyStroke(VK_TAB, CTRL_SHIFT),
            KeyStroke.getKeyStroke(VK_W, CTRL_DOWN_MASK), KeyStroke.getKeyStroke(VK_T, CTRL_DOWN_MASK))
    }
}
