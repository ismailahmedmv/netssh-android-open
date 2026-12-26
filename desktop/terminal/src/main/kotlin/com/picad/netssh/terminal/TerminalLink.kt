package com.picad.netssh.terminal

import com.jediterm.core.util.TermSize
import com.jediterm.terminal.TtyConnector
import com.picad.netssh.SshSession
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

/** What the terminal is joined to. [start] is called once, with the view's real size; nothing is read, written or resized before it. */
interface TerminalLink {
    val output: InputStream
    fun start(columns: Int, rows: Int)
    fun write(bytes: ByteArray)
    fun resize(columns: Int, rows: Int)
    fun close()
}

class SshLink(private val session: SshSession) : TerminalLink {
    override val output get() = session.output
    override fun start(columns: Int, rows: Int) = session.start(columns, rows)
    override fun write(bytes: ByteArray) = session.write(bytes)
    override fun resize(columns: Int, rows: Int) = session.resize(columns, rows)
    override fun close() = session.close()
}

/** JediTerm's side of the link. JediTerm reads on one thread and writes, resizes and closes on another. */
internal class LinkConnector(private val link: TerminalLink, private val onSize: (TermSize) -> Unit) : TtyConnector {
    private val begun = CountDownLatch(1)
    private val closed = AtomicBoolean()
    // The reader keeps half a character until the rest arrives, and shows malformed bytes as U+FFFD.
    private val reader by lazy { InputStreamReader(link.output, Charsets.UTF_8) }

    override fun read(buf: CharArray, offset: Int, length: Int): Int = try {
        begun.await()
        if (closed.get()) -1 else reader.read(buf, offset, length)
    } catch (_: IOException) { -1 } catch (_: InterruptedException) { -1 }

    override fun ready() = begun.count == 0L && !closed.get() && runCatching { reader.ready() }.getOrDefault(false)

    override fun write(bytes: ByteArray) {
        if (begun.count > 0 || closed.get()) return
        try { link.write(bytes) } catch (e: IOException) { throw e } catch (e: Exception) { throw IOException(e) }
    }
    override fun write(string: String) = write(string.toByteArray())

    override fun resize(termSize: TermSize) {
        if (closed.get()) return
        onSize(termSize)
        if (begun.count == 0L) { runCatching { link.resize(termSize.columns, termSize.rows) }; return }
        begun.countDown()
        try { link.start(termSize.columns, termSize.rows) } catch (_: Exception) { close() }
    }

    override fun close() { if (closed.compareAndSet(false, true)) { begun.countDown(); runCatching { link.close() } } }
    override fun isConnected() = !closed.get()
    override fun waitFor() = 0
    override fun getName() = "NET SSH"
}
