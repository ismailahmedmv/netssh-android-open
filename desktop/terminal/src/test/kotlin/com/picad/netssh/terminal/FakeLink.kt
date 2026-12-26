package com.picad.netssh.terminal

import org.junit.Assume.assumeFalse
import java.awt.GraphicsEnvironment
import java.awt.event.KeyEvent
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.LinkedBlockingQueue
import javax.swing.JFrame
import javax.swing.SwingUtilities

/** A server that shows what the test feeds it and remembers what it gets. Each [feed] is one read. */
class FakeLink : TerminalLink {
    private val chunks = LinkedBlockingQueue<ByteArray>()
    private val got = ByteArrayOutputStream()
    @Volatile var started: Pair<Int, Int>? = null
    val sizes: MutableList<Pair<Int, Int>> = java.util.Collections.synchronizedList(mutableListOf())
    @Volatile var closes = 0
    val sent get() = synchronized(got) { got.toString(Charsets.UTF_8) }
    fun forget() = synchronized(got) { got.reset() }

    fun feed(b: ByteArray) { chunks.put(b) }
    fun feed(s: String) = feed(s.toByteArray())
    fun end() = feed(ByteArray(0))

    override val output = object : InputStream() {
        private var now = ByteArray(0); private var at = 0; private var over = false
        private fun fill(): Boolean { while (at == now.size && !over) { now = chunks.take(); at = 0; if (now.isEmpty()) over = true }; return !over }
        override fun read(): Int = if (fill()) now[at++].toInt() and 255 else -1
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (!fill()) return -1
            val n = minOf(len, now.size - at); now.copyInto(b, off, at, at + n); at += n; return n
        }
        override fun available() = now.size - at
    }
    override fun start(columns: Int, rows: Int) { check(started == null); started = columns to rows }
    override fun write(bytes: ByteArray) { synchronized(got) { got.write(bytes) } }
    override fun resize(columns: Int, rows: Int) { sizes += columns to rows }
    override fun close() { closes++; end() }
}

fun <T> edt(f: () -> T): T {
    if (SwingUtilities.isEventDispatchThread()) return f()
    var r: Result<T>? = null
    SwingUtilities.invokeAndWait { r = runCatching(f) }
    return r!!.getOrThrow()
}

fun waitFor(what: String, ok: () -> Boolean) {
    val end = System.nanoTime() + 10_000_000_000
    while (!ok()) { if (System.nanoTime() > end) throw AssertionError("Timed out: $what"); Thread.sleep(10) }
}

fun needsDisplay() = assumeFalse("needs a display", GraphicsEnvironment.isHeadless())

/** A view in a real window, with its link started. */
class Shown(width: Int = 900, height: Int = 560, val link: FakeLink = FakeLink(), make: (FakeLink) -> TerminalView = { TerminalView(it) }) : AutoCloseable {
    val view = edt { make(link) }
    val frame = edt { JFrame().apply { add(view.component); setSize(width, height); isVisible = true } }
    init { waitFor("start") { link.started != null } }
    val text get() = view.widget.terminalTextBuffer.let { b -> b.lock(); try { b.getScreenLines() } finally { b.unlock() } }
    fun press(code: Int, mods: Int = 0, char: Char = KeyEvent.CHAR_UNDEFINED) = edt {
        KeyEvent(view.panel, KeyEvent.KEY_PRESSED, 0, mods, code, char).also { view.panel.processKeyEvent(it) }
    }
    fun type(char: Char, mods: Int = 0) = edt { view.panel.processKeyEvent(KeyEvent(view.panel, KeyEvent.KEY_TYPED, 0, mods, KeyEvent.VK_UNDEFINED, char)) }
    override fun close() { edt { view.dispose(); frame.dispose() } }
}
