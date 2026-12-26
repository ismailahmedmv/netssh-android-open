package com.picad.netssh

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import com.termux.terminal.SshBridge
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.terminal.TextStyle
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.IOUtils
import net.schmizz.sshj.connection.channel.direct.LocalPortForwarder
import net.schmizz.sshj.connection.channel.direct.Parameters
import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import net.schmizz.sshj.userauth.password.PasswordFinder
import net.schmizz.sshj.userauth.password.Resource
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.PublicKey
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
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
        known(id, fp)?.let { return it }
        // One question at a time: the app has a single prompt slot. Look again once it is our turn, the previous answer may have saved this host.
        return runCatching { asking.lockInterruptibly(); try { known(id, fp) ?: ask(id, type, fp) } finally { asking.unlock() } }.getOrDefault(false)
    }
    /** true = trusted, false = changed key (refuse, user must remove it from Known Hosts), null = never seen. */
    private fun known(id: String, fp: String): Boolean? = Vault.s.knownHosts.firstOrNull { it.host == id }?.let { it.fingerprint == fp }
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
    override fun findExistingAlgorithms(hostname: String, port: Int): List<String> = Vault.s.knownHosts.filter { it.host == "$hostname:$port" }
        .flatMap { if (it.type == "ssh-rsa") listOf("rsa-sha2-512", "rsa-sha2-256", "ssh-rsa") else listOf(it.type) }
}

/** An SSH connection that checks host keys. [via]: the jump host's connection it goes through, if any. */
private class Client : SSHClient(DefaultConfig()) {
    var via: SSHClient? = null
    private val hostKeys = TofuVerifier()
    init { addHostKeyVerifier(hostKeys); connectTimeout = 15000; timeout = 0; transport.timeoutMs = 300_000 }   // 5 minutes, the time the user has to answer about the host key

    /** sshj waits without limit for a server that accepts the connection and then says nothing. Cut the connection if no host key arrives in time. */
    override fun onConnect() {
        val line = (via ?: this).socket; val done = CountDownLatch(1); val late = AtomicBoolean()
        thread(name = "ssh-wait", isDaemon = true) { if (!done.await(30, TimeUnit.SECONDS) && !hostKeys.reached) { late.set(true); runCatching { line?.close() } } }
        try { super.onConnect() } catch (e: Exception) { throw if (late.get()) SocketTimeoutException("Connection timed out. Check the host and your network.") else e } finally { done.countDown() }
    }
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
    @Volatile private var jump: SSHClient? = null
    private var shell: Session.Shell? = null
    private var sshSession: Session? = null
    private var lastCols = 0; private var lastRows = 0
    private val forwardSockets = java.util.concurrent.CopyOnWriteArrayList<ServerSocket>()   // filled on the ssh thread, closed from the UI thread
    @Volatile private var closed = false

    private fun say(text: String) = main.post { term.emulator.append(text.toByteArray(), text.toByteArray().size); onTextChanged(term) }

    fun applyTheme() {
        val t = themeNamed(Vault.s.settings.theme); val c = term.emulator.mColors.mCurrentColors
        c[TextStyle.COLOR_INDEX_BACKGROUND] = t.bg; c[TextStyle.COLOR_INDEX_FOREGROUND] = t.fg; c[TextStyle.COLOR_INDEX_CURSOR] = t.cursor
    }

    private fun newClient() = Client().apply {
        connection.keepAlive.keepAliveInterval = 30   // must be set before connect(): sshj only starts the keep-alive thread at connect time
    }

    private fun auth(c: SSHClient, h: Host) {
        val key = Vault.key(h.keyId)
        if (key != null) {
            val pem = Secrets.get(key.secretAccount) ?: throw Exception("The private key for this host is missing.")
            val pp = Secrets.get(key.passphraseAccount)
            val kp = c.loadKeys(pem, null, if (pp.isNullOrEmpty()) null else object : PasswordFinder {
                override fun reqPassword(r: Resource<*>?) = pp.toCharArray(); override fun shouldRetry(r: Resource<*>?) = false })
            runCatching { c.authPublickey(h.username, kp); return }
        }
        val pw = Secrets.get(h.passwordAccount)
        if (!pw.isNullOrEmpty()) { c.authPassword(h.username, pw); return }
        if (key == null) throw Exception("No password or key set for this host.")
        throw Exception("Authentication failed. Check the username, password or key.")
    }

    private fun stopIfClosed() { if (closed) throw Exception("Session closed") }

    fun start() = thread(name = "ssh-$id") {
        applyTheme()
        var started = false
        try {
            say("\u001b[2mConnecting to ${host.hostname}:${host.port}…\u001b[0m\r\n")
            // Store each client before it connects, so closing the session while it is still connecting can hang up.
            val c = newClient(); client = c
            val jh = Vault.host(host.jumpHostId)
            if (jh != null) {
                val j = newClient(); jump = j; c.via = j; stopIfClosed(); j.connect(jh.hostname, jh.port); stopIfClosed(); auth(j, jh); stopIfClosed()
                c.connectVia(j.newDirectConnection(host.hostname, host.port))
            } else { stopIfClosed(); c.connect(host.hostname, host.port) }
            stopIfClosed(); auth(c, host); stopIfClosed()
            val ss = c.startSession(); sshSession = ss
            lastCols = term.emulator.mColumns; lastRows = term.emulator.mRows
            ss.allocatePTY("xterm-256color", lastCols, lastRows, 0, 0, emptyMap())
            val sh = ss.startShell(); shell = sh
            stopIfClosed(); started = true
            main.post { connected.value = true; status.value = "Connected" }
            startForwards(c)
            Vault.s.snippets.firstOrNull { it.id == host.startupSnippetId }?.let { send((it.script + "\n").toByteArray()) }
            thread(name = "ssh-in-$id") {
                val buf = ByteArray(4096)
                while (!closed) {
                    val n = SshBridge.readInput(term, buf); if (n < 0) break
                    var data = buf.copyOf(n)
                    if (Vault.s.settings.backspaceCtrlH) data = data.map { if (it == 0x7f.toByte()) 0x08 else it }.toByteArray()
                    runCatching { sh.outputStream.write(data); sh.outputStream.flush() }.onFailure { if (!closed) break }
                }
            }
            val inp = sh.inputStream; val buf = ByteArray(8192)
            while (true) {
                val n = inp.read(buf); if (n < 0) break
                val chunk = buf.copyOf(n)
                main.post { term.emulator.append(chunk, chunk.size); onTextChanged(term); checkResize() }
            }
            say("\r\n\u001b[33m[Session closed]\u001b[0m\r\n")
        } catch (e: Exception) {
            if (!closed) say("\r\n\u001b[31m${friendly(e)}\u001b[0m\r\n")
        } finally {
            main.post { connected.value = false; status.value = "Disconnected" }
            // Closed early or never logged in: hang up here. After a normal session the connection stays for SFTP and port forwards until the user closes it.
            if (closed || !started) {
                forwardSockets.forEach { runCatching { it.close() } }
                runCatching { client?.disconnect() }; runCatching { jump?.disconnect() }
            }
        }
    }

    private fun startForwards(c: SSHClient) {
        Vault.s.forwards.filter { it.hostId == host.id && it.enabled }.forEach { f ->
            runCatching {
                val ss = ServerSocket(); ss.reuseAddress = true; ss.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), f.localPort)); forwardSockets += ss
                // Not sshj's own listen(): that ends for good when one connection is refused, and never ends once the session is closed.
                thread(name = "fwd-${f.localPort}") {
                    while (!ss.isClosed) {
                        val s = runCatching { ss.accept() }.getOrNull()
                        if (s == null) Thread.sleep(100) else thread(name = "fwd-${f.localPort}-conn") { Tunnel(c, s, f).run() }
                    }
                }
                say("\u001b[2mForwarding localhost:${f.localPort} → ${f.remoteHost}:${f.remotePort}\u001b[0m\r\n")
            }.onFailure { say("\u001b[31mPort ${f.localPort}: ${it.message}\u001b[0m\r\n") }
        }
    }

    fun checkResize() {
        val e = term.emulator ?: return
        if (e.mColumns != lastCols || e.mRows != lastRows) {
            lastCols = e.mColumns; lastRows = e.mRows
            val sh = shell ?: return; val c = lastCols; val r = lastRows
            thread { runCatching { sh.changeWindowDimensions(c, r, 0, 0) } }
        }
    }

    fun send(b: ByteArray) { term.write(b, 0, b.size) }
    fun send(s: String) = send(s.toByteArray())

    fun openSftp(): SFTPClient = client?.newSFTPClient() ?: throw Exception("Not connected")

    fun disconnect() {
        closed = true
        SshBridge.close(term)
        forwardSockets.forEach { runCatching { it.close() } }
        // Separate steps: closing the shell fails on a dead connection, and that must not skip the disconnects.
        thread { runCatching { shell?.close(); sshSession?.close() }; runCatching { client?.disconnect() }; runCatching { jump?.disconnect() } }
    }

    companion object {
        fun friendly(e: Throwable): String {
            val m = (e.message ?: e.toString())
            return when {
                e is java.net.SocketTimeoutException || m.contains("timed out", true) -> "Connection timed out. Check the host and your network."
                e is java.net.ConnectException || m.contains("refused", true) -> "Connection refused. Is SSH running on that port?"
                e is java.net.UnknownHostException -> "Could not connect to the host. Check the hostname/IP and port."
                m.contains("HostKey", true) || m.contains("host key", true) -> "WARNING: the host key was not accepted. If it has CHANGED, remove it from Known Hosts only if you trust this change."
                e is net.schmizz.sshj.userauth.UserAuthException -> "Authentication failed. Check the username, password or key."
                else -> m
            }
        }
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

/** One-tap "add my public key to the server": logs in (usually with the password), appends the key to
 *  ~/.ssh/authorized_keys with correct permissions (skipping duplicates), then verifies key login works. */
object KeyInstaller {
    private fun open(h: Host): Pair<SSHClient, SSHClient?> {
        val jh = Vault.host(h.jumpHostId)
        if (jh == null) { val c = Client(); c.connect(h.hostname, h.port); return c to null }
        val j = Client()
        try {
            j.connect(jh.hostname, jh.port)
            val jk = Vault.key(jh.keyId); val jpw = Secrets.get(jh.passwordAccount)
            if (jk != null) runCatching { j.authPublickey(jh.username, loadKey(j, jk)) }
            if (!j.isAuthenticated && !jpw.isNullOrEmpty()) j.authPassword(jh.username, jpw)
            if (!j.isAuthenticated) throw Exception("Could not log in to the jump host ${jh.title}.")
            val c = Client(); c.via = j; c.connectVia(j.newDirectConnection(h.hostname, h.port)); return c to j
        } catch (e: Exception) { runCatching { j.disconnect() }; throw e }   // the caller only closes what it gets back
    }

    private fun loadKey(c: SSHClient, k: SshKey): net.schmizz.sshj.userauth.keyprovider.KeyProvider {
        val pem = Secrets.get(k.secretAccount) ?: throw Exception("The private key is missing.")
        val pp = Secrets.get(k.passphraseAccount)
        return c.loadKeys(pem, null, if (pp.isNullOrEmpty()) null else object : PasswordFinder {
            override fun reqPassword(r: Resource<*>?) = pp.toCharArray(); override fun shouldRetry(r: Resource<*>?) = false })
    }

    /** Returns a user-facing result message; throws with a friendly message on failure. */
    fun install(h: Host, username: String, password: String, key: SshKey): String {
        val line = key.publicKey.trim().replace("'", "").replace("\n", " ")
        if ((!line.startsWith("ssh-") && !line.startsWith("ecdsa-")) || (line.split(" ").getOrNull(1)?.length ?: 0) < 60) throw Exception("This key has no valid public key. Delete it and import it again.")
        val target = h.copy(username = username)
        val (c, j) = open(target)
        try {
            try {
                if (password.isNotEmpty()) c.authPassword(username, password)
                else { val k = Vault.key(h.keyId); if (k != null) c.authPublickey(username, loadKey(c, k)) else throw Exception("Enter the server password.") }
            } catch (e: net.schmizz.sshj.userauth.UserAuthException) { throw Exception("Login failed — check the username and password.") }
            val cmd = "umask 077; mkdir -p ~/.ssh && touch ~/.ssh/authorized_keys && chmod 700 ~/.ssh && chmod 600 ~/.ssh/authorized_keys && " +
                "if grep -qF '$line' ~/.ssh/authorized_keys; then echo NETSSH_EXISTS; else " +
                "if [ -n \"\$(tail -c 1 ~/.ssh/authorized_keys)\" ]; then echo >> ~/.ssh/authorized_keys; fi; " +   // a last line without a line end would swallow the new key
                "printf '%s\\n' '$line' >> ~/.ssh/authorized_keys && echo NETSSH_ADDED; fi"
            val out = c.startSession().use { s -> val r = s.exec(cmd); val o = r.inputStream.bufferedReader().readText(); r.join(15, TimeUnit.SECONDS); o }
            if (!out.contains("NETSSH_")) throw Exception("The server did not accept the key (is this a standard OpenSSH server?).")
            val existed = out.contains("NETSSH_EXISTS")
            // Verify key login with a fresh connection.
            val ok = runCatching { val (c2, j2) = open(target); try { c2.authPublickey(username, loadKey(c2, key)); c2.isAuthenticated } finally { c2.disconnect(); j2?.disconnect() } }.getOrDefault(false)
            return (if (existed) "The key was already on the server. " else "Key added to ~/.ssh/authorized_keys. ") +
                (if (ok) "Key login verified ✓" else "Could not verify key login — the server may not allow public-key authentication.")
        } finally { c.disconnect(); j?.disconnect() }
    }
}
