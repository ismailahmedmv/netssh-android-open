package com.picad.netssh.terminal

import com.picad.netssh.Themes
import org.junit.Before
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.event.InputEvent.*
import java.awt.event.KeyEvent
import java.awt.event.KeyEvent.*
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.util.Random
import javax.swing.JMenuItem
import javax.swing.KeyStroke
import kotlin.test.*

class TerminalViewTest {
    @Before fun display() = needsDisplay()

    private val board get() = Toolkit.getDefaultToolkit().systemClipboard
    private fun clip(s: String) = board.setContents(StringSelection(s), null)
    private fun clip() = board.getData(DataFlavor.stringFlavor) as String

    @Test fun startsOnceWithTheRealSizeThenResizes() = Shown().use { s ->
        val (c, r) = s.link.started!!
        assertEquals(edt { s.view.panel.terminalSizeFromComponent!!.let { it.columns to it.rows } }, c to r)
        assertTrue(c != 80 && r != 24); assertEquals(c to r, s.view.columns.value to s.view.rows.value)
        edt { s.frame.setSize(600, 400) }
        waitFor("resize") { s.link.sizes.isNotEmpty() && s.view.columns.value < c && s.view.rows.value < r }
        val before = s.view.columns.value
        s.view.setFontSize(99)
        waitFor("fewer columns") { s.view.columns.value < before }
        assertEquals(s.link.sizes.last(), s.view.columns.value to s.view.rows.value)
    }

    @Test fun notShownNotStarted() {
        val link = FakeLink(); val v = edt { TerminalView(link) }
        Thread.sleep(200); assertNull(link.started)
        edt { v.dispose() }; waitFor("closed") { link.closes == 1 }
    }

    @Test fun theServerCantResizeOrWriteTheClipboard() = Shown().use { s ->
        clip("mine"); val size = s.view.columns.value
        s.link.feed("\u001b]52;c;ZXZpbA==\u0007\u001b]52;c;?\u0007\u001b[8;10;20tstill here")
        waitFor("text") { "still here" in s.text }
        assertEquals("mine", clip()); assertEquals("", s.link.sent); assertEquals(size, s.view.columns.value)
        assertTrue(s.link.sizes.isEmpty())
    }

    @Test fun title() = Shown().use { s ->
        s.link.feed("\u001b]0;root@web\u202E: ~\u0007"); waitFor("title") { s.view.title.value == "root@web: ~" }
    }

    @Test fun keysToTheServer() = Shown().use { s ->
        fun sends(what: String, f: () -> Unit) { s.link.forget(); f(); waitFor("$what, got ${s.link.sent.map { it.code }}") { s.link.sent == what } }
        s.link.feed("x"); waitFor("ready") { "x" in s.text }
        sends("\u0003") { s.press(VK_C, CTRL_DOWN_MASK, '\u0003') }
        edt { s.view.selectAll() }
        sends("\u0003") { s.press(VK_C, CTRL_DOWN_MASK, '\u0003') }   // also with a selection
        sends("\u000c") { s.press(VK_L, CTRL_DOWN_MASK, '\u000c') }
        sends("\u0006") { s.press(VK_F, CTRL_DOWN_MASK, '\u0006') }
        sends("\u0016") { s.press(VK_V, CTRL_DOWN_MASK, '\u0016') }
        sends("\u001b[1;5A") { s.press(VK_UP, CTRL_DOWN_MASK) }
        sends("a") { s.press(VK_A, 0, 'a'); s.type('a') }
        sends("@") { s.press(VK_Q, CTRL_DOWN_MASK or ALT_DOWN_MASK or ALT_GRAPH_DOWN_MASK, '@'); s.type('@', CTRL_DOWN_MASK or ALT_DOWN_MASK or ALT_GRAPH_DOWN_MASK) }
        sends("\u007f") { s.press(VK_BACK_SPACE, 0, '\b') }
        sends("\u001b\u007f") { s.press(VK_BACK_SPACE, ALT_DOWN_MASK, '\b') }
        s.view.setBackspaceCtrlH(true)
        sends("\b") { s.press(VK_BACK_SPACE, 0, '\b') }
        sends("\u007f") { s.press(VK_BACK_SPACE, CTRL_DOWN_MASK, '\u007f') }
        sends("df -h\r") { s.view.runText("df -h") }
    }

    @Test fun windowKeys() = Shown().use { s ->
        s.link.feed("x"); waitFor("ready") { "x" in s.text }
        s.press(VK_W, CTRL_DOWN_MASK, '\u0017'); waitFor("^W to the shell") { s.link.sent == "\u0017" }
        val got = mutableListOf<KeyStroke>(); edt { s.view.onWindowKey = { got += it } }; s.link.forget()
        val all = listOf(s.press(VK_W, CTRL_DOWN_MASK, '\u0017'), s.press(VK_T, CTRL_DOWN_MASK, '\u0014'), s.press(VK_TAB, CTRL_DOWN_MASK, '\t'), s.press(VK_TAB, CTRL_DOWN_MASK or SHIFT_DOWN_MASK, '\t'))
        assertTrue(all.all { it.isConsumed }); assertEquals(TerminalView.DEFAULT_WINDOW_KEYS, got.toSet()); assertEquals(4, got.size)
        // Alt+F4 and Alt+Space are for Windows.
        assertFalse(s.press(VK_F4, ALT_DOWN_MASK).isConsumed); assertFalse(s.press(VK_SPACE, ALT_DOWN_MASK, ' ').isConsumed)
        s.press(VK_A, 0, 'a'); s.type('a'); waitFor("a") { s.link.sent == "a" }
    }

    @Test fun copyAndPaste() = Shown().use { s ->
        s.link.feed("hello 漢字"); waitFor("text") { "hello" in s.text }
        clip("old"); s.press(VK_C, CTRL_SHIFT, '\u0003'); assertEquals("old", clip())   // nothing selected
        edt { s.view.selectAll() }; s.press(VK_C, CTRL_SHIFT, '\u0003'); assertEquals("hello 漢字", clip().trim())
        clip("a\nb\u001b[201~\u0003")
        s.press(VK_V, CTRL_SHIFT, '\u0016'); waitFor("plain paste") { s.link.sent == "a\rb[201~" }
        s.link.feed("\u001b[?2004hready"); waitFor("bracketed") { "ready" in s.text }; s.link.forget()
        s.press(VK_INSERT, SHIFT_DOWN_MASK); waitFor("bracketed paste") { s.link.sent == "\u001b[200~a\rb[201~\u001b[201~" }
    }

    @Test fun menuHasTheDesignsItems() = Shown().use { s ->
        val items = edt { s.view.panel.menu().components.filterIsInstance<JMenuItem>() }
        assertEquals(listOf("Copy", "Paste", "Select All", "Find", "Clear"), items.map { it.text }); assertFalse(items[0].isEnabled)
    }

    @Test fun findAndClear() = Shown().use { s ->
        s.link.feed((1..100).joinToString("\r\n") { "line $it" }); waitFor("text") { "line 100" in s.text }
        s.press(VK_F, CTRL_SHIFT, '\u0006'); assertNotNull(s.view.widget.findBar)
        s.view.clear(); edt {}
        assertFalse("line 50" in s.text); assertEquals(0, s.view.widget.terminalTextBuffer.historyLinesCount)
    }

    @Test fun linksOpenOnlyWithCtrl() {
        val opened = mutableListOf<String>()
        Shown(make = { TerminalView(it, openUrl = { u -> opened += u }) }).use { s ->
            val width = s.view.columns.value; val long = "https://picad.dev/" + "a".repeat(width)
            s.link.feed("https://a.com/x \u001b]8;;http://b.com/\u0007text\u001b]8;;\u0007 \u001b]8;;file:///c:/x\u0007bad\u001b]8;;\u0007\r\n$long\r\n\u001b[?1000hdone")
            waitFor("text") { "done" in s.text }
            val cell = s.view.panel.run { (pixelWidth - 4) / width to pixelHeight / s.view.rows.value }
            fun click(col: Int, row: Int, mods: Int) = edt {
                for (id in listOf(MouseEvent.MOUSE_PRESSED, MouseEvent.MOUSE_RELEASED, MouseEvent.MOUSE_CLICKED))
                    s.view.panel.dispatchEvent(MouseEvent(s.view.panel, id, 0, mods or BUTTON1_DOWN_MASK, 4 + col * cell.first + 2, row * cell.second + 3, 1, false, MouseEvent.BUTTON1))
            }
            click(3, 0, 0); click(17, 0, 0); assertEquals(emptyList(), opened)
            s.link.forget()
            click(3, 0, CTRL_DOWN_MASK); click(17, 0, CTRL_DOWN_MASK); click(2, 2, CTRL_DOWN_MASK); click(22, 0, CTRL_DOWN_MASK)
            assertEquals(listOf("https://a.com/x", "http://b.com/", long), opened)
        }
    }

    @Test fun hugeCountsAreHarmless() = Shown().use { s ->
        for (n in listOf("999999999", "2147483647", "4294967295")) for (c in "@ABCDEFGHJKLMPSTXdfr`") s.link.feed("\u001b[$n${c}x\u001b[$n;$n$c")
        s.link.feed("\u001b[r\u001b[H\u001b[2Jalive"); waitFor("alive") { "alive" in s.text }
        assertTrue(s.view.widget.terminalTextBuffer.historyLinesCount <= 10_000); assertEquals(0, s.link.closes)
    }

    @Test fun randomBytesDontStopTheSession() = Shown().use { s ->
        val rnd = Random(7); val image = BufferedImage(900, 560, BufferedImage.TYPE_INT_RGB)
        val bits = listOf("\u001b[", "\u001b]", "\u001b", ";", "?", "999999999", "m", "H", "\u0007", "\u001b\\", "漢", "r", "L", "@", "38;5;300m", "48;2;1m")
        repeat(300) {
            val b = ByteArray(200); rnd.nextBytes(b); s.link.feed(b)
            s.link.feed((1..60).joinToString("") { bits[rnd.nextInt(bits.size)] })
            if (it % 20 == 0) edt { image.createGraphics().let { g -> s.view.component.printAll(g); g.dispose() } }
        }
        s.link.feed("\u0007\u001b\\\u001bcalive"); waitFor("alive") { "alive" in s.text }
        assertEquals(0, s.link.closes)
    }

    @Test fun themeChangesOldTextToo() = Shown().use { s ->
        s.link.feed("\u001b[31mred\u001b[0m plain"); waitFor("text") { "plain" in s.text }
        s.view.setTheme(Themes.first { it.light })
        val image = BufferedImage(900, 560, BufferedImage.TYPE_INT_RGB)
        edt { image.createGraphics().let { g -> s.view.component.printAll(g); g.dispose() } }
        assertEquals(0xFAFAFA, image.getRGB(300, 300) and 0xFFFFFF)
        val dark = 0x191F36; assertTrue((0 until 400).none { x -> (0 until 100).any { y -> image.getRGB(x, y) and 0xFFFFFF == dark } })
    }

    @Test fun theEndClosesTheLinkAndKeysAreHarmless() = Shown().use { s ->
        s.link.feed("bye"); s.link.end(); waitFor("closed") { s.link.closes == 1 }
        s.press(VK_A, 0, 'a'); s.type('a'); s.view.runText("ls"); assertTrue("bye" in s.text)
    }

    @Test fun disposeStopsEveryThread() {
        fun ours() = Thread.getAllStackTraces().keys.filter { it.name.startsWith("netssh-") || it.name.startsWith("JediTerm") || it.name.startsWith("TerminalEmulator") }
        waitFor("earlier tests' threads") { ours().isEmpty() }
        val some = List(3) { Shown() }; some.forEach { it.link.feed("hello") }
        assertTrue(ours().isNotEmpty())
        some.forEach { it.close(); edt { it.view.dispose() } }
        waitFor("no threads, but ${ours().map { it.name }}") { ours().isEmpty() }
        some.forEach { assertEquals(1, it.link.closes) }
    }

    @Test fun disposeFreesAStuckWrite() {
        val link = object : TerminalLink by FakeLink() {
            val gate = java.util.concurrent.CountDownLatch(1); @Volatile var writing = false; @Volatile var on = false
            override fun start(columns: Int, rows: Int) { on = true }
            override fun write(bytes: ByteArray) { writing = true; while (gate.count > 0) runCatching { gate.await() } }
            override fun close() = gate.countDown()
        }
        val v = edt { TerminalView(link) }; val f = edt { javax.swing.JFrame().apply { add(v.component); setSize(500, 300); isVisible = true } }
        waitFor("start") { link.on }; v.runText("x"); waitFor("writing") { link.writing }
        edt { v.dispose(); f.dispose() }
        waitFor("freed") { Thread.getAllStackTraces().keys.none { it.name.startsWith("netssh-terminal") && it.stackTrace.any { l -> "write" in l.methodName } } }
    }
}
