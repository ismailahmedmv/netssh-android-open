package com.picad.netssh

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import net.schmizz.keepalive.KeepAliveProvider
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.channel.OpenFailException
import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.transport.TransportException
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import net.schmizz.sshj.userauth.UserAuthException
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.BindException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.PublicKey
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.locks.ReentrantLock
import javax.net.SocketFactory
import kotlin.concurrent.thread

enum class SessionStatus { CONNECTING, CONNECTED, DISCONNECTED }

/** What the user must decide about a server's host key. [changed]: it differs from the saved one, so the connection is refused and this only explains why. */
data class HostKeyQuestion(val host: String, val type: String, val fingerprint: String, val changed: Boolean)

/** Asks about an unknown host key. Called on a background thread and may block. The thread is interrupted when the answer
 *  is no longer needed (session closed, 5 minutes passed), so close the dialog then. The screens set it; until then every unknown key is refused. */
fun interface HostKeyAsker { fun trust(q: HostKeyQuestion): Boolean }

object HostKeys { @Volatile var asker: HostKeyAsker = HostKeyAsker { false } }

/** Where passwords, private keys and passphrases come from. Tests replace it. */
internal fun interface CredentialSource { fun get(account: String): String? }
internal object Credentials { @Volatile var source = CredentialSource { Secrets.get(it) } }

/** A failure whose message is already a sentence for the user. */
class SshError(message: String, cause: Throwable? = null) : IOException(message, cause)

private const val TIMED_OUT = "Connection timed out. Check the host and your network."

/** A sentence for the user for anything that can go wrong in SSH or SFTP. */
fun friendlySshError(e: Throwable): String {
    val all = generateSequence(e) { it.cause }.take(10).toList()
    val text = all.joinToString(" ") { it.message ?: "" }
    fun has(s: String) = text.contains(s, ignoreCase = true)
    return when {
        all.any { it is SshError } -> all.first { it is SshError }.message!!
        all.any { it is UnknownHostException } -> "Could not find the host. Check the hostname or IP address."
        all.any { it is SocketTimeoutException || it is TimeoutException } || has("timed out") || has("timeout expired") -> TIMED_OUT
        all.any { it is NoRouteToHostException } || has("unreachable") -> "Could not reach the host. Check the address and your network."
        all.any { it is ConnectException } -> "Connection refused. Is SSH running on that port?"
        all.any { it is OpenFailException } -> "The server refused to open the connection."
        has("reach a settlement") -> "This server only offers old encryption methods that are not supported."
        has("does not support SSHv2") || has("identification") -> "The answer did not come from an SSH server. Check the port."
        has("encountered EOF") || has("disconnected") || has("keep-alive") || all.any { it is SocketException } -> "The connection was lost."
        all.any { it is UserAuthException } -> "Login failed. Check the username, password or key."
        else -> (all.last().message ?: e.toString()).filter { !it.isISOControl() }.take(300)
    }
}

private fun daemon(name: String, block: () -> Unit) = thread(name = name, isDaemon = true, block = block)
/** Runs [block] after [ms], unless the returned future is cancelled first. */
internal fun later(ms: Long, block: () -> Unit): CompletableFuture<Void> =
    CompletableFuture<Void>().also { f -> CompletableFuture.delayedExecutor(ms, TimeUnit.MILLISECONDS).execute { if (f.complete(null)) block() } }

/** Trust on first use. Unknown keys are asked about once and saved; a key that differs from the saved one is always refused. */
internal class TofuVerifier : HostKeyVerifier {
    private val answer = CompletableFuture<Boolean>()
    private var accepted: String? = null
    /** The server has shown its key, so it is alive and any further waiting is for the user. */
    @Volatile var reached = false; private set
    /** Why the key was refused, for the user. */
    @Volatile var refusal: String? = null; private set

    fun cancel() { answer.complete(false) }

    override fun verify(hostname: String, port: Int, key: PublicKey): Boolean {
        reached = true
        val id = "$hostname:$port"; val (type, fp) = KeyGen.fingerprint(key)
        if (fp == accepted) return true   // a later key exchange in the same connection
        val ok = when (known(id, fp)) { true -> true; false -> changed(id, type, fp); null -> ask(id, type, fp) }
        if (ok) accepted = fp
        return ok
    }

    /** True: saved and the same. False: saved and different. Null: not saved. */
    private fun known(id: String, fp: String): Boolean? =
        Vault.s.knownHosts.filter { it.host.equals(id, true) }.ifEmpty { return null }.any { it.fingerprint.trimEnd('=') == fp }

    private fun changed(id: String, type: String, fp: String): Boolean {
        refusal = "WARNING: the host key of $id has CHANGED, so the connection was refused. Someone may be intercepting it, or the server was reinstalled. If you trust the change, remove $id from Known Hosts and connect again."
        if (!answer.isDone) daemon("ssh-host-key") { runCatching { HostKeys.asker.trust(HostKeyQuestion(id, type, fp, true)) } }
        return false
    }

    private fun ask(id: String, type: String, fp: String): Boolean {
        refusal = "The host key of $id was not accepted."
        if (answer.isDone) return false
        val asking = daemon("ssh-host-key") {
            runCatching {
                oneAtATime.lockInterruptibly()
                try {
                    // Another session may have asked about the same server while this one waited. So save the answer before the next one gets its turn.
                    val ok = known(id, fp) ?: HostKeys.asker.trust(HostKeyQuestion(id, type, fp, false))
                    if (ok && !answer.isDone) runCatching { Vault.update { s -> if (s.knownHosts.any { it.host.equals(id, true) }) s else s.copy(knownHosts = s.knownHosts + KnownHost(id, type, fp)) } }
                    answer.complete(ok)
                } finally { oneAtATime.unlock() }
            }.onFailure { answer.complete(false) }
        }
        val yes = try { answer.get(5, TimeUnit.MINUTES) } catch (_: TimeoutException) { false } finally { asking.interrupt() }
        if (!yes) return false
        return if (known(id, fp) == false) changed(id, type, fp) else { refusal = null; true }
    }

    /** Asks the server for the kind of key we saved, so a server with several host keys doesn't look changed. */
    override fun findExistingAlgorithms(hostname: String, port: Int): List<String> =
        Vault.s.knownHosts.filter { it.host.equals("$hostname:$port", true) }
            .flatMap { if (it.type == "ssh-rsa") listOf("rsa-sha2-512", "rsa-sha2-256", "ssh-rsa") else listOf(it.type) }

    private companion object { val oneAtATime = ReentrantLock() }
}

/** A connection to [host], through its jump host if it has one. [close] works at any moment and from any thread. */
internal class SshLink(private val host: Host) : Closeable {
    private val sockets = mutableListOf<Socket>()
    private val clients = mutableListOf<SSHClient>()
    private val verifiers = mutableListOf<TofuVerifier>()
    private var closed = false
    private var up = false

    /** Connects and logs in. [login] can replace the normal login to the host itself, but not to the jump host. */
    fun connect(login: (SSHClient) -> Unit = { logIn(it, host) }): SSHClient {
        try {
            val jump = host.jumpHostId?.takeIf { it.isNotBlank() && it != host.id }
                ?.let { Vault.host(it) ?: throw SshError("The jump host of this host no longer exists. Edit the host and choose another one.") }
            val via = jump?.let { j ->
                try { open(j, null).also { logIn(it, j) } } catch (e: Exception) { throw SshError("Jump host ${j.title}: ${friendlySshError(e)}", e) }
            }
            val c = open(host, via); login(c)
            synchronized(this) { if (closed) throw SshError("The connection was closed."); up = true }
            return c
        } catch (e: Throwable) { kill(); disconnect(); throw e }
    }

    private fun open(h: Host, via: SSHClient?): SSHClient {
        val v = TofuVerifier(); val c = SSHClient(DefaultConfig().apply { keepAliveProvider = KeepAliveProvider.KEEP_ALIVE })
        synchronized(this) { if (closed) throw SshError("The connection was closed."); clients += c; verifiers += v }
        c.addHostKeyVerifier(v); c.socketFactory = sockets(); c.connectTimeout = 15_000
        c.transport.timeoutMs = 330_000              // the user has 5 minutes to answer about the host key
        c.connection.keepAlive.keepAliveInterval = 30   // must be set before connecting, or sshj never starts it
        // sshj waits without limit for a server that accepts the connection but says nothing.
        val silent = later(silenceMs) { if (!v.reached) kill() }
        try {
            if (via == null) c.connect(h.hostname.trim(), h.port)
            else c.connectVia(try { via.newDirectConnection(h.hostname.trim(), h.port) } catch (e: OpenFailException) { throw SshError("The jump host could not reach ${h.hostname}:${h.port}.", e) })
        } catch (e: Exception) {
            v.refusal?.let { throw SshError(it, e) }
            if (silent.isDone) throw SshError(TIMED_OUT, e)
            throw e
        } finally { silent.cancel(false) }
        c.transport.timeoutMs = 60_000
        return c
    }

    internal companion object { @Volatile var silenceMs = 25_000L }   // tests shorten it

    private fun sockets() = object : SocketFactory() {
        override fun createSocket(): Socket = Socket().also { s ->
            s.tcpNoDelay = true
            synchronized(this@SshLink) { if (closed) { s.close(); throw SocketException("closed") }; sockets += s }
        }
        override fun createSocket(host: String, port: Int): Socket = throw UnsupportedOperationException()
        override fun createSocket(host: InetAddress, port: Int): Socket = throw UnsupportedOperationException()
        override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = throw UnsupportedOperationException()
        override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = throw UnsupportedOperationException()
    }

    private fun kill() = synchronized(this) { sockets.toList() }.forEach { runCatching { it.close() } }
    private fun disconnect() = synchronized(this) { clients.toList() }.asReversed().forEach { runCatching { it.disconnect() } }

    override fun close() {
        val wasUp = synchronized(this) { if (closed) return; closed = true; up }
        synchronized(this) { verifiers.toList() }.forEach { it.cancel() }
        // While connecting, only cut the sockets: connect() then fails and cleans up. (sshj's disconnect() would leave it waiting.)
        if (!wasUp) kill() else daemon("ssh-bye") { val limit = later(3_000, ::kill); disconnect(); limit.cancel(false); kill() }
    }
}

/** Key first, then the saved password. Throws [SshError] saying what was tried. */
internal fun logIn(c: SSHClient, h: Host) {
    if (h.username.isBlank()) throw SshError("No username set for ${h.title}.")
    val user = h.username.trim(); val key = Vault.key(h.keyId); val pw = Credentials.source.get(h.passwordAccount)
    if (key == null && pw.isNullOrEmpty())
        throw SshError(if (h.keyId.isNullOrBlank()) "No password or key set for this host." else "The key chosen for this host no longer exists. Edit the host and choose another one.")
    var keyProblem: String? = null
    if (key != null) try { c.authPublickey(user, savedKey(key)); return } catch (e: SshError) { keyProblem = e.message } catch (e: UserAuthException) {
        failIfLost(e); keyProblem = if (c.userAuth.hadPartialSuccess()) "The server accepted the key but also wants a password." else "The server did not accept the key."
    }
    if (pw.isNullOrEmpty()) throw SshError("Login failed. $keyProblem No password is saved for this host.")
    try { c.authPassword(user, pw) } catch (e: UserAuthException) {
        failIfLost(e); throw SshError("Login failed. " + if (keyProblem == null) "Check the username and password." else "$keyProblem The password was not accepted either.", e)
    }
}

/** A dropped connection during login must not look like a wrong password. */
internal fun failIfLost(e: UserAuthException) {
    val causes = generateSequence<Throwable>(e) { it.cause }.take(10).toList()
    if (causes.any { it is TimeoutException }) throw SshError(TIMED_OUT, e)
    val lost = causes.firstOrNull { it is TransportException } ?: return
    val why = lost.message.orEmpty().filter { !it.isISOControl() }.take(200)
    throw SshError("The server closed the connection during login" + (if (why.isBlank() || "EOF" in why) "." else ": $why"), e)
}

internal fun savedKey(k: SshKey) = KeyGen.load(
    Credentials.source.get(k.secretAccount) ?: throw SshError("The private key \"${k.label}\" is missing on this computer. Import it again."), Credentials.source.get(k.passphraseAccount))

/** Bytes from the SSH threads to one reader. A writer waits when it is full. Unlike PipedInputStream it doesn't care which threads read, or whether they die. */
internal class OutputPipe(private val limit: Int = 256 * 1024) : InputStream() {
    private val lock = Object(); private val chunks = ArrayDeque<ByteArray>()
    private var pos = 0; private var size = 0; private var ended = false

    /** Copies the bytes in, waiting for room. False: the pipe has ended. */
    fun put(b: ByteArray, n: Int = b.size, wait: Boolean = true): Boolean = synchronized(lock) {
        while (wait && size >= limit && !ended) lock.wait()
        if (ended) return false
        if (n > 0) { chunks += b.copyOf(n); size += n; lock.notifyAll() }
        true
    }
    /** The app's own lines never wait. */
    fun say(text: String) { put(text.toByteArray(), wait = false) }
    /** The reader still gets what is already here, then -1. */
    fun end() = synchronized(lock) { ended = true; lock.notifyAll() }

    override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xff }
    override fun read(b: ByteArray, off: Int, len: Int): Int = synchronized(lock) {
        if (len == 0) return 0
        while (size == 0) {
            if (ended) return -1
            try { lock.wait() } catch (_: InterruptedException) { Thread.currentThread().interrupt(); throw InterruptedIOException() }
        }
        var n = 0
        while (n < len && size > 0) {
            val c = chunks.first(); val k = minOf(len - n, c.size - pos)
            c.copyInto(b, off + n, pos, pos + k); n += k; pos += k; size -= k
            if (pos == c.size) { chunks.removeFirst(); pos = 0 }
        }
        lock.notifyAll(); n
    }
    override fun available(): Int = synchronized(lock) { size }
}

/** One terminal session: connects (through a jump host if set), opens a shell, runs the startup snippet and the host's port forwards. */
class SshSession(val host: Host) {
    val id: String = newId()
    private val statusFlow = MutableStateFlow(SessionStatus.CONNECTING)
    private val errorFlow = MutableStateFlow<String?>(null)
    private val pipe = OutputPipe()
    private val link = SshLink(host)
    private val input = LinkedBlockingQueue<ByteArray>()   // an empty array means: the size changed
    private val listeners = mutableListOf<ServerSocket>()
    private val tunnels = mutableSetOf<Socket>()
    @Volatile private var size = 80 to 24
    private var started = false
    @Volatile private var over = false
    private var feeder: Thread? = null

    val status: StateFlow<SessionStatus> = statusFlow.asStateFlow()
    /** A sentence for the user when it failed, else null. */
    val error: StateFlow<String?> = errorFlow.asStateFlow()
    /** The shell's output as raw bytes, plus the app's own lines ("Connecting to ..."). Ends when the session is over. */
    val output: InputStream get() = pipe
    /** The connected client, for SFTP. Null when not connected. */
    @Volatile var client: SSHClient? = null; private set

    /** Starts connecting in the background. Works once. */
    fun start(columns: Int, rows: Int) {
        synchronized(this) { if (started || over) return; started = true }
        resize(columns, rows)
        daemon("ssh-$id") {
            try { run(); finish(null) } catch (e: Throwable) { finish(friendlySshError(e)) }
        }
    }

    /** Sends typed bytes as they are (the terminal view applies the backspace setting). Never waits; what is typed while connecting is sent once the shell is open. */
    fun write(bytes: ByteArray) {
        if (over || bytes.isEmpty()) return
        input += bytes.copyOf()
    }

    fun resize(columns: Int, rows: Int) {
        if (over || columns < 1 || rows < 1 || size == columns to rows) return
        size = columns to rows; input += ByteArray(0)
    }

    /** Ends the session. Safe at any time and more than once; doesn't wait for the network. */
    fun close() = finish(null, byUser = true)

    private fun run() {
        pipe.say("\u001b[2mConnecting to ${host.hostname}:${host.port}…\u001b[0m\r\n")
        val c = link.connect()
        val ses = c.startSession(); val first = size
        ses.allocatePTY("xterm-256color", first.first, first.second, 0, 0, emptyMap())
        val sh = ses.startShell()
        synchronized(this) {
            if (over) return
            client = c; statusFlow.value = SessionStatus.CONNECTED
            feeder = daemon("ssh-in-$id") { runCatching { feed(sh, first) } }
        }
        Vault.s.forwards.filter { it.hostId == host.id && it.enabled }.forEach { listen(c, it) }
        daemon("ssh-err-$id") { runCatching { copy(sh.errorStream) } }   // normally empty with a terminal, but unread bytes would stall the shell
        copy(sh.inputStream)
    }

    private fun copy(from: InputStream) { val buf = ByteArray(16_384); while (true) { val n = from.read(buf); if (n < 0 || !pipe.put(buf, n)) return } }

    private fun feed(sh: Session.Shell, first: Pair<Int, Int>) {
        var sent = first; val out = sh.outputStream
        Vault.s.snippets.firstOrNull { it.id == host.startupSnippetId }?.takeIf { it.script.isNotBlank() }?.let { sn ->
            // Nobody is asked for values here, and sending "{{name}}" itself could do harm.
            if (sn.variables.isNotEmpty()) pipe.say("\r\n\u001b[33m[Startup snippet not run: it asks for ${sn.variables.joinToString()}]\u001b[0m\r\n")
            else { out.write((sn.script.replace("\r\n", "\n") + "\n").toByteArray()); out.flush() }
        }
        while (true) {
            val b = input.take()
            if (b.isNotEmpty()) { out.write(b); out.flush() }
            else size.let { if (it != sent) { sh.changeWindowDimensions(it.first, it.second, 0, 0); sent = it } }
        }
    }

    private fun finish(problem: String?, byUser: Boolean = false) {
        val wasUp = synchronized(this) {
            if (over) return
            over = true; errorFlow.value = problem
            (client != null).also { client = null; statusFlow.value = SessionStatus.DISCONNECTED }
        }
        synchronized(this) { listeners + tunnels }.forEach { runCatching { it.close() } }   // nothing is added once over is set
        feeder?.interrupt(); input.clear(); link.close()
        if (problem != null) pipe.say("\r\n\u001b[31m$problem\u001b[0m\r\n") else if (wasUp && !byUser) pipe.say("\r\n\u001b[33m[Session closed]\u001b[0m\r\n")
        pipe.end()
    }

    private fun listen(c: SSHClient, f: PortForward) {
        val ss = ServerSocket()
        try {
            if (f.localPort !in 1..65535 || f.remotePort !in 1..65535) throw SshError("not a valid port number.")
            synchronized(this) { if (over) return; ss.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), f.localPort)); listeners += ss }
        } catch (e: Exception) {
            runCatching { ss.close() }
            pipe.say("\u001b[31mPort ${f.localPort}: ${if (e is BindException) "already in use on this computer, or not allowed." else friendlySshError(e)}\u001b[0m\r\n"); return
        }
        daemon("fwd-${f.localPort}") { ss.use { runCatching { while (true) {
            val s = ss.accept()
            if (synchronized(this) { !over && tunnels.add(s) }) daemon("fwd-${f.localPort}-conn") {
                runCatching { s.use { relay(c, it, f) } }; synchronized(this) { tunnels -= s }
            } else s.close()
        } } } }
        pipe.say("\u001b[2mForwarding localhost:${f.localPort} → ${f.remoteHost}:${f.remotePort}\u001b[0m\r\n")
    }

    // Not sshj's LocalPortForwarder: that one stops listening for good after a single refused connection.
    private fun relay(c: SSHClient, s: Socket, f: PortForward) {
        s.tcpNoDelay = true
        c.newDirectConnection(f.remoteHost, f.remotePort).use { ch ->
            val up = daemon("fwd-${f.localPort}-up") {
                runCatching { pump(s.getInputStream(), ch.outputStream) }.onFailure { ch.inputStream.close() }   // the program here is gone, so stop reading for it
                runCatching { ch.outputStream.close() }
            }
            pump(ch.inputStream, s.getOutputStream()); s.shutdownOutput()
            while (up.isAlive && ch.isOpen) up.join(500)
        }
    }
    private fun pump(from: InputStream, to: OutputStream) { val buf = ByteArray(16_384); while (true) { val n = from.read(buf); if (n < 0) return; to.write(buf, 0, n); to.flush() } }
}
