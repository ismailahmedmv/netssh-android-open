package com.picad.netssh

// Port forwarding over an open connection. No Android imports, so it can be tested without a phone.

import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.channel.Channel
import net.schmizz.sshj.connection.channel.OpenFailException
import net.schmizz.sshj.connection.channel.forwarded.ConnectListener
import net.schmizz.sshj.connection.channel.forwarded.RemotePortForwarder
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

private fun daemon(name: String, block: () -> Unit) = thread(name = name, isDaemon = true, block = block)
private fun pump(from: InputStream, to: OutputStream) { val buf = ByteArray(16_384); while (true) { val n = from.read(buf); if (n < 0) return; to.write(buf, 0, n); to.flush() } }

/** Passes data both ways between [s] and [ch]. Returns when both directions have ended, so nothing is cut off when one side has said all it has to say. */
private fun relay(s: Socket, ch: Channel) {
    s.tcpNoDelay = true
    val up = daemon("fwd-up") {
        runCatching { pump(s.getInputStream(), ch.outputStream) }.onFailure { runCatching { ch.inputStream.close() } }   // the program here is gone, so stop reading for it
        runCatching { ch.outputStream.close() }
    }
    pump(ch.inputStream, s.getOutputStream()); s.shutdownOutput()
    while (up.isAlive && ch.isOpen) up.join(500)
}

/** What the rule does, for lists and for the terminal. [host]: the name of the server. */
fun PortForward.summary(host: String) = when (kind) {
    "remote" -> "$host:$localPort → $remoteHost:$remotePort via this phone"
    "dynamic" -> "SOCKS5 proxy on localhost:$localPort via $host"
    else -> "localhost:$localPort → $remoteHost:$remotePort via $host"
}

/** One rule that runs over [c]. [open] throws an [SshError] with a sentence for the user. */
internal class Forwarding(private val c: SSHClient, private val f: PortForward) : Closeable {
    private val things = mutableSetOf<Closeable>()   // open ports and connections
    private var closed = false

    /** False: too late, it is closed already. */
    private fun keep(x: Closeable): Boolean = synchronized(this) { !closed && things.add(x) }.also { if (!it) runCatching { x.close() } }
    private fun drop(x: Closeable) { runCatching { x.close() }; synchronized(this) { things -= x } }

    override fun close() { val all = synchronized(this) { closed = true; things.toList().also { things.clear() } }; all.forEach { runCatching { it.close() } } }

    fun open() {
        if (f.localPort !in 1..65535 || f.kind != "dynamic" && f.remotePort !in 1..65535) throw SshError("Ports must be between 1 and 65535.")
        if (f.kind != "dynamic" && f.remoteHost.isBlank()) throw SshError("The rule has no destination address.")
        if (f.kind == "remote") return onServer()
        // Both loopback addresses: Android's own getLoopbackAddress() is only ::1, and many apps ask for 127.0.0.1.
        listen("127.0.0.1"); runCatching { listen("::1") }   // some networks have no IPv6
    }

    private fun listen(address: String) {
        val port = ServerSocket(); port.reuseAddress = true
        try { port.bind(InetSocketAddress(InetAddress.getByName(address), f.localPort)) } catch (e: IOException) {
            port.close()
            val why = e.message.orEmpty()
            throw SshError(if ("EACCES" in why || "denied" in why) "Port ${f.localPort} isn't allowed on this device. Use 1024 or higher." else "Port ${f.localPort} is already in use on this device.", e)
        }
        if (!keep(port)) return
        daemon("fwd-${f.localPort}") {
            while (!port.isClosed) {
                val s = runCatching { port.accept() }.getOrNull()
                if (s == null) Thread.sleep(100) else if (keep(s)) daemon("fwd-${f.localPort}-conn") {
                    try { if (f.kind == "dynamic") proxy(s) else relay(s, c.newDirectConnection(f.remoteHost.trim(), f.remotePort)) } catch (_: IOException) {} finally { drop(s) }
                }
            }
        }
    }

    // ---- Remote: a port on the server ----
    private fun onServer() {
        // "localhost": only programs on the server itself can use the port, not everyone who can reach the server.
        try { c.remotePortForwarder.bind(RemotePortForwarder.Forward("localhost", f.localPort), ConnectListener { ch ->
            val s = Socket()
            if (!keep(s)) return@ConnectListener ch.reject(OpenFailException.Reason.ADMINISTRATIVELY_PROHIBITED, "closed")
            try {
                try { s.connect(InetSocketAddress(f.remoteHost.trim(), f.remotePort), 15_000) }
                catch (e: Exception) { ch.reject(OpenFailException.Reason.CONNECT_FAILED, "not reachable"); return@ConnectListener }
                ch.confirm(); relay(s, ch)
            } catch (_: IOException) {} finally { runCatching { ch.close() }; drop(s) }
        }) } catch (e: IOException) { throw SshError("The server refused to open port ${f.localPort}. It may be in use, or the server may not allow it.", e) }
    }

    // ---- Dynamic: a SOCKS5 proxy (RFC 1928). No sign-in and only CONNECT, which is what browsers and other apps use. ----
    private fun proxy(s: Socket) {
        val inp = DataInputStream(s.getInputStream()); val out = s.getOutputStream()
        fun say(vararg b: Int) { out.write(ByteArray(b.size) { b[it].toByte() }); out.flush() }
        fun answer(code: Int) = say(5, code, 0, 1, 0, 0, 0, 0, 0, 0)
        s.soTimeout = 30_000
        try {
            if (inp.readUnsignedByte() != 5) return say(5, 0xff)
            val methods = ByteArray(inp.readUnsignedByte()).also { inp.readFully(it) }
            if (0.toByte() !in methods) return say(5, 0xff)   // the app insists on a password
            say(5, 0)
            if (inp.readUnsignedByte() != 5) return answer(1)
            val command = inp.readUnsignedByte(); inp.readUnsignedByte()
            val to = when (inp.readUnsignedByte()) {
                1 -> InetAddress.getByAddress(ByteArray(4).also { inp.readFully(it) }).hostAddress
                3 -> String(ByteArray(inp.readUnsignedByte()).also { inp.readFully(it) })   // the server looks the name up
                4 -> InetAddress.getByAddress(ByteArray(16).also { inp.readFully(it) }).hostAddress
                else -> return answer(8)
            }
            val port = inp.readUnsignedShort()
            if (command != 1) return answer(7)
            val ch = try { c.newDirectConnection(to, port) } catch (e: IOException) { return answer(5) }
            s.soTimeout = 0
            answer(0); relay(s, ch)
        } catch (_: EOFException) {}
    }
}
