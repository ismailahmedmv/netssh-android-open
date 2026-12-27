package com.picad.netssh

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import com.termux.terminal.SshBridge
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.terminal.TextStyle
import net.schmizz.keepalive.KeepAliveProvider
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.IOUtils
import net.schmizz.sshj.connection.channel.OpenFailException
import net.schmizz.sshj.connection.channel.direct.LocalPortForwarder
import net.schmizz.sshj.connection.channel.direct.Parameters
import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.PublicKey
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread

data class HostKeyPrompt(val host: String, val type: String, val fingerprint: String, val changed: Boolean, val answer: CompletableFuture<Boolean>)

object Sessions {
    val open = mutableStateListOf<SshSession>()
    val active = mutableStateOf<SshSession?>(null)
    val hostKeyPrompt = mutableStateOf<HostKeyPrompt?>(null)
    var viewRefresh: (() -> Unit)? = null

    fun connect(h: Host): SshSession {
        val s = SshSession(h); open.add(s); active.value = s; s.start()
        // Only the time: [h] can be an old copy (Duplicate session), and saving it would undo later edits or bring back a deleted host.
        Vault.update { v -> v.copy(hosts = v.hosts.map { if (it.id == h.id) it.copy(lastConnected = System.currentTimeMillis()) else it }) }
        return s
    }
    fun close(s: SshSession) { s.disconnect(); open.remove(s); if (active.value == s) active.value = null }
}

/** Trust-on-first-use verifier; asks the user (blocking the connect thread) for unknown or changed keys. */
class TofuVerifier : HostKeyVerifier {
    /** The server has shown its key, so any further waiting is for the user. */
    @Volatile var reached = false; private set

    override fun verify(hostname: String, port: Int, key: PublicKey): Boolean {
        reached = true
        val id = "$hostname:$port"
        val (type, fp) = KeyGen.fingerprint(key)
        known(id, fp)?.let { answered(id, fp, it); return it }
        // One question at a time: the app has a single prompt slot. Look again once it is our turn, the previous answer may have saved this host.
        return runCatching { asking.lockInterruptibly(); try { known(id, fp) ?: ask(id, type, fp) } finally { asking.unlock() } }.getOrDefault(false).also { answered(id, fp, it) }
    }
    /** Why the key was refused, for the user. */
    @Volatile var refusal: String? = null; private set
    private fun answered(id: String, fp: String, ok: Boolean) {
        refusal = if (ok) null else if (known(id, fp) == false) "WARNING: the host key of $id has CHANGED, so the connection was refused. Someone may be intercepting it, or the server was reinstalled. If you trust the change, remove $id from Known Hosts and connect again."
            else "The host key of $id was not accepted."
    }
    /** true = trusted, false = changed key (refuse, user must remove it from Known Hosts), null = never seen. */
    private fun known(id: String, fp: String): Boolean? = Vault.s.knownHosts.filter { it.host.equals(id, true) }.ifEmpty { return null }.any { it.fingerprint.trimEnd('=') == fp }
    private fun ask(id: String, type: String, fp: String): Boolean {
        val main = Handler(Looper.getMainLooper()); val f = CompletableFuture<Boolean>(); val prompt = HostKeyPrompt(id, type, fp, false, f)
        main.post { Sessions.hostKeyPrompt.value = prompt }
        val ok = runCatching { f.get(5, TimeUnit.MINUTES) }.getOrDefault(false)
        // Wait until the answer is saved before the next connection may ask (never on the main thread, so this can't deadlock).
        val saved = CountDownLatch(1)
        main.post {
            if (Sessions.hostKeyPrompt.value === prompt) Sessions.hostKeyPrompt.value = null   // nobody answered in time, or the session was closed
            if (ok) Vault.update { s -> s.copy(knownHosts = s.knownHosts.filter { it.host != id } + KnownHost(id, type, fp)) }
            saved.countDown()
        }
        runCatching { saved.await(10, TimeUnit.SECONDS) }
        return ok
    }
    private companion object { val asking = ReentrantLock() }   // shared by all connections
    /** Ask the server for the kind of key that is saved, so one with several host keys does not look changed. */
    override fun findExistingAlgorithms(hostname: String, port: Int): List<String> = Vault.s.knownHosts.filter { it.host.equals("$hostname:$port", true) }
        .flatMap { if (it.type == "ssh-rsa") listOf("rsa-sha2-512", "rsa-sha2-256", "ssh-rsa") else listOf(it.type) }
}

/** An SSH connection that checks host keys. [via]: the jump host's connection it goes through, if any. */
private class Client : SSHClient(DefaultConfig().apply { keepAliveProvider = KeepAliveProvider.KEEP_ALIVE }) {   // asks for an answer, so a dead connection is noticed
    var via: SSHClient? = null
    private val hostKeys = TofuVerifier()
    init { addHostKeyVerifier(hostKeys); connectTimeout = 15000; timeout = 0; transport.timeoutMs = 330_000   // the user has 5 minutes to answer about the host key
        connection.keepAlive.keepAliveInterval = 30 }   // must be set before connect(): sshj only starts the keep-alive thread at connect time

    /** sshj waits without limit for a server that accepts the connection and then says nothing. Cut the connection if no host key arrives in time. */
    override fun onConnect() {
        val line = (via ?: this).socket; val done = CountDownLatch(1); val late = AtomicBoolean()
        thread(name = "ssh-wait", isDaemon = true) { if (!done.await(30, TimeUnit.SECONDS) && !hostKeys.reached) { late.set(true); runCatching { line?.close() } } }
        try { super.onConnect() } catch (e: Exception) { throw hostKeys.refusal?.let { SshError(it, e) } ?: if (late.get()) SshError(TIMED_OUT, e) else e } finally { done.countDown() }
        transport.timeoutMs = 60_000
    }
}

/** Runs [block] after [ms], unless the returned future is cancelled first. */
internal fun later(ms: Long, block: () -> Unit): Future<*> = timer.schedule({ thread(isDaemon = true) { block() } }, ms, TimeUnit.MILLISECONDS)
private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "ssh-later").apply { isDaemon = true } }

/** A connection to [host], through its jump host if it has one. [close] works at any moment and from any thread. */
internal class SshLink(private val host: Host) : Closeable {
    private val clients = mutableListOf<Client>()
    private var closed = false

    /** Connects and logs in. [login] can replace the normal login to the host itself, but not to the jump host. */
    fun connect(login: (SSHClient) -> Unit = { logIn(it, host) }): SSHClient = try {
        val jump = jumpHostOf(host)
        val via = jump?.let { j -> try { add().also { it.connect(j.hostname, j.port); logIn(it, j) } } catch (e: Exception) { throw SshError("Jump host ${j.title}: ${friendlySshError(e)}", e) } }
        val c = add(); c.via = via
        if (via == null) c.connect(host.hostname, host.port)
        else c.connectVia(try { via.newDirectConnection(host.hostname, host.port) } catch (e: OpenFailException) { throw SshError("The jump host could not reach ${host.hostname}:${host.port}.", e) })
        login(c); synchronized(this) { if (closed) throw SshError("The connection was closed.") }
        c
    } catch (e: Throwable) { close(); throw e }

    /** Kept before it connects, so [close] can hang up while it is still connecting. */
    private fun add(): Client = synchronized(this) { if (closed) throw SshError("The connection was closed."); Client().also { clients += it } }
    override fun close() = synchronized(this) { closed = true; clients.toList() }.asReversed().forEach { runCatching { it.disconnect() }; runCatching { it.socket?.close() } }
}

/**
 * What the server sends, on its way to the screen. The connection waits when the screen falls behind, or a flood of output
 * (`yes`, a large file) would fill the memory and block every tap. [post] runs a piece on the main thread, [show] draws one.
 */
internal class OutputFeed(private val limit: Int = 256 * 1024, private val post: (() -> Unit) -> Unit, private val show: (ByteArray) -> Unit) {
    private val lock = Object(); private var waiting = ByteArrayOutputStream(); private var posted = false; private var ended = false

    /** [wait] is only for the connection's own thread, never the main one. */
    fun put(b: ByteArray, n: Int = b.size, wait: Boolean = true) = synchronized(lock) {
        while (wait && waiting.size() >= limit && !ended) lock.wait()
        if (ended) return
        waiting.write(b, 0, n)
        if (!posted) { posted = true; post(::draw) }
    }
    private fun draw() {
        val all = synchronized(lock) { waiting.toByteArray().also { waiting = ByteArrayOutputStream(); lock.notifyAll() } }
        // In small pieces with a turn for taps and drawing in between.
        show(all.copyOf(minOf(all.size, PIECE)))
        rest(all, PIECE)
    }
    private fun rest(all: ByteArray, from: Int) {
        if (from < all.size) post { show(all.copyOfRange(from, minOf(all.size, from + PIECE))); rest(all, from + PIECE) }
        else synchronized(lock) { if (waiting.size() > 0) post(::draw) else posted = false }
    }
    fun end() = synchronized(lock) { ended = true; lock.notifyAll() }
    private companion object { const val PIECE = 32 * 1024 }
}

/** One connection of a port forward: [s] is the program on this phone, the other end is [f]'s destination. */
private class Tunnel(c: SSHClient, s: Socket, f: PortForward) :
    LocalPortForwarder.ForwardedChannel(c.connection, s, Parameters("127.0.0.1", f.localPort, f.remoteHost, f.remotePort)) {
    fun run() { try { open(); start() } catch (e: Exception) { IOUtils.closeQuietly(socket, this) } }
}

class SshSession(val host: Host) : TerminalSessionClient {
    val id = newId()
    private val main = Handler(Looper.getMainLooper())
    val term: TerminalSession = SshBridge.create(this, 80, 24)
    val title = mutableStateOf(host.title)
    val connected = mutableStateOf(false)
    val status = mutableStateOf("Connecting…")
    @Volatile var client: SSHClient? = null; private set
    private val link = SshLink(host)
    private val feed = OutputFeed(post = { main.post(it) }) { term.emulator.append(it, it.size); onTextChanged(term) }
    private val input = LinkedBlockingQueue<ByteArray>()   // an empty array means: look at the size again
    private val forwardSockets = java.util.concurrent.CopyOnWriteArrayList<ServerSocket>()   // filled on the ssh thread, closed from the UI thread
    @Volatile private var closed = false

    private fun say(text: String) = feed.put(text.toByteArray(), wait = false)

    fun applyTheme() {
        val t = themeNamed(Vault.s.settings.theme); val c = term.emulator.mColors.mCurrentColors
        c[TextStyle.COLOR_INDEX_BACKGROUND] = t.bg; c[TextStyle.COLOR_INDEX_FOREGROUND] = t.fg; c[TextStyle.COLOR_INDEX_CURSOR] = t.cursor
    }

    fun start() = thread(name = "ssh-$id") {
        applyTheme()
        // The terminal's own queue is small, and the app freezes when it is full. So empty it all the time, also while the server is slow or gone.
        thread(name = "ssh-keys-$id", isDaemon = true) { val buf = ByteArray(4096); while (true) { val n = SshBridge.readInput(term, buf); if (n < 0) break; input += buf.copyOf(n) } }
        var started = false; var feeder: Thread? = null
        try {
            say("\u001b[2mConnecting to ${host.hostname}:${host.port}…\u001b[0m\r\n")
            val c = link.connect(); client = c
            val ss = c.startSession(); val first = size()
            ss.allocatePTY("xterm-256color", first.first, first.second, 0, 0, emptyMap())
            val sh = ss.startShell()
            if (closed) throw SshError("Session closed")
            started = true
            main.post { connected.value = true; status.value = "Connected" }
            startForwards(c)
            feeder = thread(name = "ssh-in-$id", isDaemon = true) { runCatching { type(sh, first) } }
            val inp = sh.inputStream; val buf = ByteArray(8192)
            while (true) { val n = inp.read(buf); if (n < 0) break; feed.put(buf, n) }
            say("\r\n\u001b[33m[Session closed]\u001b[0m\r\n")
        } catch (e: Exception) {
            if (!closed) say("\r\n\u001b[91m${friendlySshError(e)}\u001b[0m\r\n")
        } finally {
            main.post { connected.value = false; status.value = "Disconnected" }
            SshBridge.close(term); feeder?.interrupt(); input.clear()   // nobody reads what is typed any more
            // Closed early or never logged in: hang up here. After a normal session the connection stays for SFTP and port forwards until the user closes it.
            if (closed || !started) { forwardSockets.forEach { runCatching { it.close() } }; link.close() }
        }
    }

    private fun size() = term.emulator.mColumns to term.emulator.mRows

    /** Sends the startup snippet, then what is typed, and the size when it changes. */
    private fun type(sh: Session.Shell, first: Pair<Int, Int>) {
        val out = sh.outputStream; var sent = first
        fun write(b: ByteArray) { out.write(b); out.flush() }
        Vault.s.snippets.firstOrNull { it.id == host.startupSnippetId }?.takeIf { it.script.isNotBlank() }?.let { sn ->
            // Nobody is asked for values here, and sending "{{name}}" itself could do harm.
            if (sn.variables.isNotEmpty()) say("\r\n\u001b[33m[Startup snippet not run: it asks for ${sn.variables.joinToString()}]\u001b[0m\r\n")
            else write(sn.filled().toByteArray())
        }
        while (true) {
            size().let { if (it != sent) { sent = it; sh.changeWindowDimensions(it.first, it.second, 0, 0) } }
            val b = input.take()
            if (b.isEmpty()) { Thread.sleep(100); continue }   // the keyboard slides in many steps, one message at the end is enough
            if (Vault.s.settings.backspaceCtrlH) for (i in b.indices) if (b[i] == 0x7f.toByte()) b[i] = 0x08
            write(b)
        }
    }

    private fun listen(c: SSHClient, f: PortForward, address: String) {
        val ss = ServerSocket(); forwardSockets += ss; ss.reuseAddress = true
        try { ss.bind(InetSocketAddress(InetAddress.getByName(address), f.localPort)) } catch (e: IOException) { ss.close(); throw e }
        // Not sshj's own listen(): that ends for good when one connection is refused, and never ends once the session is closed.
        thread(name = "fwd-${f.localPort}") {
            while (!ss.isClosed) {
                val s = runCatching { ss.accept() }.getOrNull()
                if (s == null) Thread.sleep(100) else thread(name = "fwd-${f.localPort}-conn") { Tunnel(c, s, f).run() }
            }
        }
    }

    private fun startForwards(c: SSHClient) {
        Vault.s.forwards.filter { it.hostId == host.id && it.enabled }.forEach { f ->
            runCatching {
                // Both loopback addresses: Android's own getLoopbackAddress() is only ::1, and many apps ask for 127.0.0.1.
                listen(c, f, "127.0.0.1"); runCatching { listen(c, f, "::1") }   // some networks have no IPv6
                say("\u001b[2mForwarding localhost:${f.localPort} → ${f.remoteHost}:${f.remotePort}\u001b[0m\r\n")
            }.onFailure { say("\u001b[91mPort ${f.localPort}: ${if (it is BindException) "already in use on this device." else friendlySshError(it)}\u001b[0m\r\n") }
        }
    }

    /** Call when the size of the terminal may have changed. */
    fun checkResize() { if (input.none { it.isEmpty() }) input += ByteArray(0) }

    fun send(b: ByteArray) { term.write(b, 0, b.size) }
    fun send(s: String) = send(s.toByteArray())

    fun disconnect() {
        closed = true
        SshBridge.close(term); feed.end()
        forwardSockets.forEach { runCatching { it.close() } }
        thread { link.close() }
    }

    // TerminalSessionClient
    override fun onTextChanged(changedSession: TerminalSession) { if (Sessions.active.value == this) Sessions.viewRefresh?.invoke() }
    override fun onTitleChanged(changedSession: TerminalSession) { changedSession.title?.takeIf { it.isNotBlank() }?.let { t -> main.post { title.value = t } } }
    override fun onSessionFinished(finishedSession: TerminalSession) {}
    override fun onCopyTextToClipboard(session: TerminalSession, text: String?) { Clip.copy(text ?: "") }
    override fun onPasteTextFromClipboard(session: TerminalSession?) { Clip.paste()?.let { term.emulator.paste(it) } }
    override fun onBell(session: TerminalSession) { Clip.vibrate() }
    override fun onColorsChanged(session: TerminalSession) {}
    override fun onTerminalCursorStateChange(state: Boolean) {}
    override fun getTerminalCursorStyle(): Int = 0
    override fun logError(tag: String?, message: String?) {}
    override fun logWarn(tag: String?, message: String?) {}
    override fun logInfo(tag: String?, message: String?) {}
    override fun logDebug(tag: String?, message: String?) {}
    override fun logVerbose(tag: String?, message: String?) {}
    override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) {}
    override fun logStackTrace(tag: String?, e: Exception?) {}
}
