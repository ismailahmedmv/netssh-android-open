package com.picad.netssh.terminal

import com.jediterm.terminal.SubstringFinder
import com.jediterm.terminal.ui.JediTermSearchComponent
import com.jediterm.terminal.ui.JediTermSearchComponentListener
import com.picad.netssh.Theme
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.KeyListener
import javax.swing.*
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

/** The find bar at the top right. JediTerm adds Enter, arrows and Esc to the field. [onKey] takes the window's own shortcuts. */
internal class FindBar(theme: Theme, onKey: (KeyEvent) -> Boolean) : JPanel(FlowLayout(FlowLayout.LEFT, 6, 6)), JediTermSearchComponent {
    private val field = JTextField(18)
    private val count = JLabel("")
    private val listeners = mutableListOf<JediTermSearchComponentListener>()
    private val buttons = listOf(
        button("↑", "Previous (Up)") { it.selectPrevFindResult() },
        button("↓", "Next (Enter)") { it.selectNextFindResult() },
        button("×", "Close (Esc)") { it.hideSearchComponent() })

    init {
        count.preferredSize = Dimension(76, 20); count.horizontalAlignment = SwingConstants.RIGHT
        field.accessibleContext.accessibleName = "Find"
        field.focusTraversalKeysEnabled = false   // so that Ctrl+Tab reaches onKey
        field.addKeyListener(object : KeyAdapter() { override fun keyPressed(e: KeyEvent) { if (onKey(e)) e.consume() } })
        field.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = search()
            override fun removeUpdate(e: DocumentEvent) = search()
            override fun changedUpdate(e: DocumentEvent) = search()
        })
        add(field); add(count); buttons.forEach { add(it) }
        style(theme)
    }

    private fun search() = listeners.forEach { it.searchSettingsChanged(field.text, true) }
    private fun button(text: String, tip: String, act: (JediTermSearchComponentListener) -> Unit) = JButton(text).apply {
        toolTipText = tip; isFocusable = false; isContentAreaFilled = false; isBorderPainted = false
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR); preferredSize = Dimension(26, 24); margin = java.awt.Insets(0, 0, 0, 0)
        addActionListener { listeners.toList().forEach(act) }
    }

    fun style(t: Theme) {
        background = t.panel; border = BorderFactory.createLineBorder(t.line)
        val f = Font(Font.DIALOG, Font.PLAIN, 13)
        field.apply {
            font = f; background = java.awt.Color(t.bg); foreground = t.ink; caretColor = t.ink
            border = BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(t.line), BorderFactory.createEmptyBorder(3, 6, 3, 6))
        }
        (buttons + count).forEach { it.font = f; it.foreground = t.ink }
    }

    override fun getComponent(): JComponent = this
    override fun requestFocus() { field.requestFocusInWindow(); field.selectAll() }
    override fun addListener(listener: JediTermSearchComponentListener) { listeners += listener }
    override fun addKeyListener(listener: KeyListener) = field.addKeyListener(listener)
    override fun onResultUpdated(results: SubstringFinder.FindResult?) {
        count.text = when {
            field.text.isEmpty() -> ""
            results == null || results.items.isEmpty() -> "No results"
            else -> "${results.selectedItem().index} of ${results.items.size}"
        }
    }
}
