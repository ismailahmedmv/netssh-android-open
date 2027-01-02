package com.picad.netssh

import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.common.config.keys.AuthorizedKeyEntry
import org.apache.sshd.common.config.keys.PublicKeyEntryResolver
import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.Signal
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.keyboard.InteractiveChallenge
import org.apache.sshd.server.auth.keyboard.KeyboardInteractiveAuthenticator
import org.apache.sshd.server.auth.keyboard.UserAuthKeyboardInteractiveFactory
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.auth.pubkey.UserAuthPublicKeyFactory
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.command.CommandFactory
import org.apache.sshd.server.forward.AcceptAllForwardingFilter
import org.apache.sshd.server.session.ServerSession
import org.apache.sshd.server.shell.ShellFactory
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.nio.file.Files
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

fun rsaPair(): KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
fun ecPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
fun freePort() = ServerSocket(0).use { it.localPort }
fun big(n: Int) = ByteArray(n) { ('a' + (it * 31 + it / 997) % 26).code.toByte() }

/** Waits for something another thread does, without a fixed sleep. */
fun until(what: String, ms: Long = 10_000, ok: () -> Boolean) {
    val end = System.nanoTime() + ms * 1_000_000
    while (!ok()) { if (System.nanoTime() > end) throw AssertionError("Timed out waiting for: $what"); Thread.sleep(5) }
}

/** A real SSH server on 127.0.0.1 with user "u", password "pw", and a small shell. [home] is its home folder. */
class TestServer(vararg keys: KeyPair = arrayOf(hostKey), password: String? = "pw") : AutoCloseable {
    val home: File = Files.createTempDirectory("sshd-home").toFile()
    val logins = AtomicInteger(); val term = ConcurrentHashMap<String, String>()
    val authorized = File(home, ".ssh/authorized_keys")
    val server: SshServer = SshServer.setUpDefaultServer().apply {
        host = "127.0.0.1"; port = 0; keyPairProvider = KeyPairProvider.wrap(*keys)
        passwordAuthenticator = PasswordAuthenticator { u, p, _ -> logins.incrementAndGet(); u == "u" && p == password }
        setPublickeyAuthenticator { u, k, s -> u == "u" && authorized.exists() &&
            AuthorizedKeyEntry.readAuthorizedKeys(authorized.toPath()).any { org.apache.sshd.common.config.keys.KeyUtils.compareKeys(it.resolvePublicKey(s, PublicKeyEntryResolver.IGNORING), k) } }
        forwardingFilter = AcceptAllForwardingFilter.INSTANCE
        shellFactory = ShellFactory { Shell() }
        commandFactory = CommandFactory { _, line -> Exec(line) }
        subsystemFactories = listOf(SftpSubsystemFactory())
        fileSystemFactory = VirtualFileSystemFactory(home.toPath())
        start()
    }
    val port get() = server.port
    fun host(id: String = newId(), keyId: String? = null, jump: String? = null, snippet: String? = null) =
        Host(id = id, label = "test", hostname = "127.0.0.1", port = port, username = "u", keyId = keyId, jumpHostId = jump, startupSnippetId = snippet)
    /** Takes no plain password, only a key or answers to its own questions: one round of questions, which may be empty. Nothing at all: it refuses without asking. "pw" is the right answer to each. */
    fun asks(round: List<String>?) = also {
        server.userAuthFactories = listOf(UserAuthPublicKeyFactory.INSTANCE, UserAuthKeyboardInteractiveFactory.INSTANCE)
        server.keyboardInteractiveAuthenticator = object : KeyboardInteractiveAuthenticator {
            override fun generateChallenge(s: ServerSession, u: String, lang: String, sub: String) =
                round?.let { r -> InteractiveChallenge().apply { interactionName = "Sign in"; interactionInstruction = ""; languageTag = ""; r.forEach { addPrompt(it, false) } } }
            override fun authenticate(s: ServerSession, u: String, given: List<String>): Boolean { answers += given; return given == round!!.map { "pw" } }
        }
    }
    val answers: MutableList<List<String>> = java.util.Collections.synchronizedList(mutableListOf())
    fun authorize(k: SshKey) { authorized.parentFile.mkdirs(); authorized.appendText(k.publicKey + "\n") }
    override fun close() { server.stop(true); home.deleteRecursively() }

    private abstract class Streams : Command {
        lateinit var inp: InputStream; lateinit var out: OutputStream; lateinit var err: OutputStream; lateinit var exit: ExitCallback
        override fun setInputStream(i: InputStream) { inp = i }
        override fun setOutputStream(o: OutputStream) { out = o }
        override fun setErrorStream(e: OutputStream) { err = e }
        override fun setExitCallback(c: ExitCallback) { exit = c }
        override fun destroy(c: ChannelSession) {}
    }
    /** Echoes lines as "<line>"; "big N" sends N bytes, "exit" ends. */
    private inner class Shell : Streams() {
        fun say(s: String) = synchronized(this) { out.write(s.toByteArray()); out.flush() }
        override fun start(c: ChannelSession, env: Environment) {
            term.putAll(env.env)
            fun size() = "${env.env[Environment.ENV_COLUMNS]}x${env.env[Environment.ENV_LINES]}"
            env.addSignalListener({ _, _ -> say("resized ${size()}\n") }, Signal.WINCH)
            thread(isDaemon = true) {
                runCatching {
                    say("ready ${size()}\n")
                    for (l in inp.bufferedReader().lineSequence()) when {
                        l == "exit" -> break
                        l.startsWith("big ") -> { out.write(big(l.drop(4).toInt())); out.flush() }
                        else -> say("<$l>\n")
                    }
                }
                exit.onExit(0)
            }
        }
    }
    private inner class Exec(val line: String) : Streams() {
        override fun start(c: ChannelSession, env: Environment) {
            thread(isDaemon = true) {
                // The command goes in through stdin: Java can't pass its quotes as an argument on Windows.
                val p = ProcessBuilder(sh, "-s").directory(home).redirectErrorStream(true).apply { environment()["HOME"] = home.path }.start()
                p.outputStream.use { it.write((line + "\n").toByteArray()) }; p.inputStream.copyTo(out); out.flush(); exit.onExit(p.waitFor())
            }
        }
    }
    companion object {
        val hostKey: KeyPair by lazy { rsaPair() }
        /** The shell that runs commands, as on a Linux server. On Windows it is the one of Git for Windows. */
        private val sh: String by lazy {
            if (!AppDirs.isWindows) "/bin/sh"
            else File(System.getenv("ProgramFiles") ?: "C:\\Program Files", "Git\\bin\\sh.exe").also { check(it.exists()) { "These tests need Git for Windows: $it is missing." } }.path
        }
    }
}

/** A fresh vault and made-up secrets for each test, and yes to every unknown key unless [HostKeys.asker] is replaced. */
abstract class SshTestBase {
    val secrets = ConcurrentHashMap<String, String>(); val questions = java.util.Collections.synchronizedList(mutableListOf<HostKeyQuestion>())
    private lateinit var dir: File; private val realSource = Credentials.source; private val open = mutableListOf<AutoCloseable>()

    @org.junit.Before fun freshVault() {
        dir = Files.createTempDirectory("vault").toFile(); Vault.init(dir)
        Credentials.source = CredentialSource { secrets[it] }
        HostKeys.asker = HostKeyAsker { questions += it; true }
    }
    @org.junit.After fun cleanUp() { open.asReversed().forEach { it.close() }; Credentials.source = realSource; HostKeys.asker = HostKeyAsker { false }; dir.deleteRecursively() }

    fun <T : AutoCloseable> T.andClose() = also { open += it }
    fun server(vararg keys: KeyPair = arrayOf(TestServer.hostKey), password: String? = "pw") = TestServer(*keys, password = password).andClose()
    fun saved(h: Host, password: String? = "pw"): Host { Vault.upsertHost(h); if (password != null) secrets[h.passwordAccount] = password; return h }
    fun newKey(): SshKey { val g = KeyGen.ed25519("me@pc"); val k = SshKey(label = "k", type = "ssh-ed25519", publicKey = g.publicKey); secrets[k.secretAccount] = g.privatePem; Vault.update { it.copy(keys = it.keys + k) }; return k }
    fun session(h: Host) = SshSession(h).also { s -> AutoCloseable { s.close() }.andClose() }
    fun started(h: Host) = session(h).also { it.start(100, 30) }
    fun connected(h: Host) = started(h).also { s -> until("connected") { s.status.value != SessionStatus.CONNECTING }; check(s.status.value == SessionStatus.CONNECTED) { s.error.value ?: "?" } }
    fun failed(h: Host): String { val s = started(h); until("failed") { s.status.value == SessionStatus.DISCONNECTED }; return s.error.value ?: "" }
    /** Reads until [text] shows up and returns everything read. */
    fun SshSession.readTo(text: String): String {
        val got = StringBuilder(); val b = ByteArray(4096)
        while (text !in got) { val n = output.read(b); if (n < 0) throw AssertionError("ended before \"$text\": $got"); got.append(String(b, 0, n)) }
        return got.toString()
    }
    fun SshSession.type(s: String) = write(s.toByteArray())
}
