package com.picad.netssh

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import com.termux.terminal.SshBridge
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.terminal.TextStyle
import net.schmizz.keepalive.KeepAliveProvider
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.channel.OpenFailException
import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.security.PublicKey
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread

data class HostKeyPrompt(val address: String, val type: String, val fingerprint: String, val answer: CompletableFuture<Boolean>)
class PasswordPrompt(val question: PasswordQuestion, val answer: CompletableFuture<PasswordAnswer?>)

object Sessions {
    val open = mutableStateListOf<SshSession>()
    val active = mutableStateOf<SshSession?>(null)
    val hostKeyPrompt = mutableStateOf<HostKeyPrompt?>(null)
    val passwordPrompt = mutableStateOf<PasswordPrompt?>(null)
    var viewRefresh: (() -> Unit)? = null

    /** [fresh]: not in the list yet. It is added once its sign-in works. */
    fun connect(h: Host, fresh: Boolean = false): SshSession {
        open.firstOrNull { it.host.id == h.id && it.end.value != null }?.let { active.value = it; it.reconnect(); return it }   // the one that ended, not one more
        return SshSession(h, fresh).also { open.add(it); active.value = it; it.reconnect() }
    }
    fun close(s: SshSession) { s.disconnect(); open.remove(s); if (active.value == s) active.value = null }
    /** The user is back in the app. */
    fun returned() { open.forEach { it.returned() }; desktop.value?.returned() }

    /** The remote desktop on the screen. */
    val desktop = mutableStateOf<DesktopModel?>(null)
    fun openDesktop(h: Host) { desktop.value?.close(); desktop.value = DesktopModel(h).also { it.start() } }
}

private val main = Handler(Looper.getMainLooper())
private val asking = ReentrantLock()   // the app shows one question at a time

/** Shows a question and waits for its answer. Interrupt the thread to take the question back; the answer is null then. Never on the main thread. */
private fun <P, A : Any> askUser(slot: MutableState<P?>, prompt: P, answer: CompletableFuture<out A?>, minutes: Long): A? = try {
    main.post { slot.value = prompt }
    answer.get(minutes, TimeUnit.MINUTES)
} catch (_: InterruptedException) { null } catch (_: TimeoutException) { null } finally { main.post { if (slot.value === prompt) slot.value = null } }

/** Asks for passwords on the screen. A password is saved only when it worked, the user ticked "Remember it" and the host is in the list. */
internal fun passwordAsker(signedIn: () -> Unit = {}) = PasswordAsker(
    remember = { h, pw -> main.post { signedIn(); if (Vault.host(h.id) != null) Secrets.set(h.passwordAccount, pw) } },
    ask = { q -> runCatching { asking.lockInterruptibly() }.getOrNull()?.let {
        try { CompletableFuture<PasswordAnswer?>().let { askUser(Sessions.passwordPrompt, PasswordPrompt(q, it), it, 24 * 60) } } finally { asking.unlock() } } })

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
        return runCatching { asking.lockInterruptibly(); try { known(id, fp) ?: ask(id, serverAddress(hostname, port), type, fp) } finally { asking.unlock() } }.getOrDefault(false).also { answered(id, fp, it) }
    }
    /** Why the key was refused, for the user. */
    @Volatile var refusal: String? = null; private set
    private fun answered(id: String, fp: String, ok: Boolean) {
        refusal = if (ok) null else if (known(id, fp) == false) "WARNING: the host key of $id has CHANGED, so the connection was refused. Someone may be intercepting it, or the server was reinstalled. If you trust the change, remove $id from Known Hosts and connect again."
            else "You didn't choose to trust this server, so NET SSH didn't connect."
    }
    /** true = trusted, false = changed key (refuse, user must remove it from Known Hosts), null = never seen. */
    private fun known(id: String, fp: String): Boolean? = Vault.s.knownHosts.filter { it.host.equals(id, true) }.ifEmpty { return null }.any { it.fingerprint.trimEnd('=') == fp }
    private fun ask(id: String, address: String, type: String, fp: String): Boolean {
        val f = CompletableFuture<Boolean>()
        val ok = askUser(Sessions.hostKeyPrompt, HostKeyPrompt(address, type, fp, f), f, 5) ?: false
        // Wait until the answer is saved before the next connection may ask (never on the main thread, so this can't deadlock).
        val saved = CountDownLatch(1)
        main.post {
            if (ok) Vault.update { s -> s.copy(knownHosts = s.knownHosts.filter { it.host != id } + KnownHost(id, type, fp)) }
            saved.countDown()
        }
        runCatching { saved.await(10, TimeUnit.SECONDS) }
        return ok
    }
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

    /** Connects and logs in. [asker] asks for passwords that aren't saved. [login] can replace the normal login to the host itself, but not to the jump host. */
    fun connect(asker: PasswordAsker? = null, login: (SSHClient) -> Unit = { logIn(it, host, asker) }): SSHClient {
        while (true) try { return connectOnce(asker, login) } catch (e: Throwable) {
            if (asker?.again() != true || synchronized(this) { closed }) { close(); throw e }
            hangUp()   // the server didn't wait for the password, so call it again
        }
    }
    private fun connectOnce(asker: PasswordAsker?, login: (SSHClient) -> Unit): SSHClient {
        val jump = jumpHostOf(host)
        val via = jump?.let { j -> try { add().also { it.connect(j.hostname, j.port); logIn(it, j, asker) } } catch (e: SignInCancelled) { throw e } catch (e: Exception) { throw SshError("Jump host ${j.title}: ${friendlySshError(e)}", e) } }
        val c = add(); c.via = via
        if (via == null) c.connect(host.hostname, host.port)
        else c.connectVia(try { via.newDirectConnection(host.hostname, host.port) } catch (e: OpenFailException) { throw SshError("The jump host could not reach ${host.hostname}:${host.port}.", e) })
        login(c); synchronized(this) { if (closed) throw SshError("The connection was closed.") }
        return c
    }

    /** Kept before it connects, so [close] can hang up while it is still connecting. */
    private fun add(): Client = synchronized(this) { if (closed) throw SshError("The connection was closed."); Client().also { clients += it } }
    private fun hangUp() = synchronized(this) { clients.toList().also { clients.clear() } }.asReversed().forEach { runCatching { it.disconnect() }; runCatching { it.socket?.close() } }
    override fun close() { synchronized(this) { closed = true }; hangUp() }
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

/** A full-screen program that was cut off can't put the terminal back to normal itself. */
private const val BACK_TO_NORMAL = "\u001b[?1049l\u001b[?1000l\u001b[?1002l\u001b[?1003l\u001b[?1006l\u001b[?2004l\u001b[?1l\u001b>\u001b[?25h\u001b7\u001b[r\u001b8\u001b[0m\r\n"

/** A terminal and its connection. The terminal stays when the connection ends, so its text is still there after "Reconnect". Use it on the main thread. */
class SshSession(host: Host, private var fresh: Boolean = false) : TerminalSessionClient {
    val id = newId()
    /** As it was saved when the last connection was started. */
    var host = host; private set
    val term: TerminalSession = SshBridge.create(this, 80, 24)
    val title = mutableStateOf(host.title)
    val connected = mutableStateOf(false)
    /** Why it isn't connected; null while it is, and while connecting. */
    val end = mutableStateOf<SessionEnd?>(null)
    /** Goes up with every connection that works, for what has to start again then. */
    val connections = mutableIntStateOf(0)
    private val passwords = passwordAsker(::addToList)
    private val feed = OutputFeed(post = { main.post(it) }) { term.emulator.append(it, it.size); onTextChanged(term) }
    @Volatile private var now: Connection? = null
    @Volatile private var closed = false
    @Volatile private var returning = false
    /** The connected client, for SFTP. It also stays after a normal end of the shell. */
    val client: SSHClient? get() = now?.client

    val status get() = if (connected.value) "Connected" else end.value?.kind?.title ?: "Connecting…"
    /** The host as it is saved now, for "Edit host". Null when it was deleted. */
    val saved get() = Vault.host(host.id) ?: host.takeIf { fresh }

    init {
        // The terminal's own queue is small, and the app freezes when it is full. So empty it all the time, also while the server is slow or gone.
        thread(name = "ssh-keys-$id", isDaemon = true) { val buf = ByteArray(4096); while (true) { val n = SshBridge.readInput(term, buf); if (n < 0) break; now?.typed(buf.copyOf(n)) } }
    }

    private fun say(text: String) = feed.put(text.toByteArray(), wait = false)

    fun applyTheme() {
        val t = themeNamed(Vault.s.settings.theme); val c = term.emulator.mColors.mCurrentColors
        c[TextStyle.COLOR_INDEX_BACKGROUND] = t.bg; c[TextStyle.COLOR_INDEX_FOREGROUND] = t.fg; c[TextStyle.COLOR_INDEX_CURSOR] = t.cursor
    }

    /** Connects, or connects again, with the host as it is saved now. False: it is connected or connecting already. */
    fun reconnect(automatic: Boolean = false): Boolean {
        val before = end.value
        if (closed || now != null && before == null) return false
        now?.close(); host = saved ?: host; title.value = host.title; end.value = null
        applyTheme()
        if (before != null) say(BACK_TO_NORMAL)
        now = Connection(host, before, automatic).also { it.start() }
        return true
    }

    /** A host that was typed as an address goes into the list once its sign-in works. */
    private fun addToList() { if (fresh && !closed) { fresh = false; if (Vault.host(host.id) == null) Vault.upsertHost(host) } }

    fun disconnect() {
        closed = true
        now?.close(); passwords.forget()
        SshBridge.close(term); feed.end()
    }

    /** The user is back in the app. Android pauses it in the background, so the connection may be gone. Connects again when nothing has to be asked. */
    fun returned() {
        if (closed || returning) return
        returning = true
        thread(name = "ssh-return-$id", isDaemon = true) { try { comeBack() } finally { returning = false } }
    }
    private fun comeBack() {
        val c = now ?: return
        if (connected.value) {
            if (c.answers()) return
            c.giveUp()
            for (i in 1..50) if (connected.value) Thread.sleep(100)
        }
        for (wait in longArrayOf(0, 2_000, 5_000)) {   // the network may need a moment
            Thread.sleep(wait)
            val again = CompletableFuture<Boolean>()
            main.post { again.complete(end.value?.kind == SessionEnd.Kind.LOST && passwords.ready(saved ?: host) && reconnect(automatic = true)) }
            if (!again.get()) return
            while (!closed && !connected.value && end.value == null) Thread.sleep(200)
        }
    }

    /** One connection, from the first try until its shell ends. [before]: how the one before it ended. */
    private inner class Connection(private val host: Host, private val before: SessionEnd?, private val automatic: Boolean) {
        private val link = SshLink(host)
        private val forwards = CopyOnWriteArrayList<Forwarding>()
        private val input = LinkedBlockingQueue<ByteArray>()   // an empty array means: look at the size again
        private val worker = thread(name = "ssh-$id", start = false) { run() }
        @Volatile var client: SSHClient? = null; private set
        @Volatile private var over = false     // nobody reads what is typed any more
        @Volatile private var silent = false   // the server stopped answering

        fun start() = worker.start()
        fun typed(b: ByteArray) { if (!over) input += b }
        fun checkSize() { if (input.none { it.isEmpty() }) typed(ByteArray(0)) }
        /** Also takes back a question that is on the screen. */
        fun close() { over = true; worker.interrupt(); forwards.forEach { it.close() }; thread { link.close() } }

        private fun run() {
            var since = 0L; var problem: Exception? = null; var feeder: Thread? = null
            try {
                say("\u001b[2mConnecting to ${host.hostname}:${host.port}…\u001b[0m\r\n")
                val c = link.connect(passwords); client = c
                val ss = c.startSession(); val first = size()
                ss.allocatePTY("xterm-256color", first.first, first.second, 0, 0, emptyMap())
                val sh = ss.startShell()
                since = SystemClock.elapsedRealtime()
                main.post { if (now === this && !closed) begun() }
                startForwards(c)
                feeder = thread(name = "ssh-in-$id", isDaemon = true) { runCatching { type(sh, first) } }
                val inp = sh.inputStream; val buf = ByteArray(8192)
                while (true) { val n = inp.read(buf); if (n < 0) break; feed.put(buf, n) }
            } catch (e: Exception) { problem = e }
            over = true; feeder?.interrupt(); input.clear()
            // After a normal end the connection stays for SFTP and port forwards, until the user closes the terminal or connects again.
            if (since == 0L || problem != null || silent || closed) { forwards.forEach { it.close() }; link.close() }
            val e = problem
            main.post { if (now === this && !closed) ended(e, if (since == 0L) null else SystemClock.elapsedRealtime() - since) }
        }

        private fun begun() {
            addToList(); connected.value = true; connections.intValue++
            // Only the time: [host] can be an old copy, and saving it would undo later edits or bring back a deleted host.
            Vault.update { v -> v.copy(hosts = v.hosts.map { if (it.id == host.id) it.copy(lastConnected = System.currentTimeMillis()) else it }) }
        }
        /** [ms]: how long it was connected; null when it never was. */
        private fun ended(e: Exception?, ms: Long?) {
            connected.value = false
            // Cancelled: back to what was there before the question, the last connection's text or nothing.
            if (ms == null && e is SignInCancelled) { if (before == null) Sessions.close(this@SshSession) else end.value = before; return }
            val why = if (ms != null) SessionEnd.after(ms, e, silent) else SessionEnd.failed(e!!)
            // Connecting again on its own: for the user it is still the connection that was lost.
            if (ms == null && automatic && isNetworkProblem(e!!)) { end.value = why.copy(kind = SessionEnd.Kind.LOST); return }
            end.value = why
            say("\r\n\u001b[33m[${why.kind.title}. ${why.message}]\u001b[0m\r\n")
        }

        /** Whether the server still answers, or refuses in words, which is an answer too. */
        fun answers(): Boolean = try {
            client?.let { it.isConnected && it.connection.sendGlobalRequest("keepalive@openssh.com", true, ByteArray(0)).retrieve(10, TimeUnit.SECONDS) != null } ?: false
        } catch (e: Exception) { client?.isConnected == true && generateSequence<Throwable>(e) { it.cause }.take(10).none { it is TimeoutException } }
        fun giveUp() { silent = true; link.close() }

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

        /** A port on this phone opens at once. The server may take its time to open one, and the shell doesn't wait for that. */
        private fun startForwards(c: SSHClient) {
            val (remote, here) = Vault.s.forwards.filter { it.hostId == host.id && it.enabled }.partition { it.kind == "remote" }
            here.forEach { start(it, c) }
            if (remote.isNotEmpty()) thread(name = "ssh-fwd-$id", isDaemon = true) { remote.forEach { start(it, c, "\r\n") } }   // there may be a prompt on this line by then
        }
        private fun start(rule: PortForward, c: SSHClient, newLine: String = "") {
            val f = Forwarding(c, rule); forwards += f
            try { f.open(); say("$newLine\u001b[2mForwarding ${rule.summary(host.title)}\u001b[0m\r\n") }
            catch (e: Exception) { f.close(); if (!over) say("$newLine\u001b[91mPort forward ${rule.label.ifBlank { rule.localPort.toString() }}: ${friendlySshError(e)}\u001b[0m\r\n") }
            if (over && (closed || now !== this)) f.close()   // closed while it was being opened
        }
    }

    private fun size() = term.emulator.mColumns to term.emulator.mRows
    /** Call when the size of the terminal may have changed. */
    fun checkResize() { now?.checkSize() }

    fun send(b: ByteArray) { term.write(b, 0, b.size) }
    fun send(s: String) = send(s.toByteArray())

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
