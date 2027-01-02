package com.picad.netssh

// Logging in and explaining what went wrong. One source for the Android and the Windows app, so no Android imports here.

import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.DisconnectReason
import net.schmizz.sshj.common.Message
import net.schmizz.sshj.common.SSHPacket
import net.schmizz.sshj.connection.channel.OpenFailException
import net.schmizz.sshj.transport.TransportException
import net.schmizz.sshj.userauth.UserAuthException
import net.schmizz.sshj.userauth.method.AuthKeyboardInteractive
import net.schmizz.sshj.userauth.method.AuthNone
import net.schmizz.sshj.userauth.method.AuthPassword
import net.schmizz.sshj.userauth.method.ChallengeResponseProvider
import net.schmizz.sshj.userauth.password.PasswordFinder
import net.schmizz.sshj.userauth.password.Resource
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeoutException

/** Where passwords, private keys and passphrases come from. Tests replace it. */
internal fun interface CredentialSource { fun get(account: String): String? }
internal object Credentials { @Volatile var source = CredentialSource { Secrets.get(it) } }

/** A failure whose message is already a sentence for the user. */
open class SshError(message: String, cause: Throwable? = null) : IOException(message, cause)

internal const val TIMED_OUT = "Connection timed out. Check the host and your network."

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

/** "203.0.113.10", with the port when it isn't 22. */
internal val Host.address get() = serverAddress(hostname, port)
internal fun serverAddress(name: String, port: Int) = if (port == 22) name else if (':' in name) "[$name]:$port" else "$name:$port"

/** The network's fault, so the same thing can work a moment later. Never a host key that was refused. */
internal fun isNetworkProblem(e: Throwable): Boolean {
    val all = generateSequence(e) { it.cause }.take(10).toList()
    return all.none { it is TransportException && it.disconnectReason == DisconnectReason.HOST_KEY_NOT_VERIFIABLE } &&
        all.any { it is SocketException || it is SocketTimeoutException || it is UnknownHostException || it is TimeoutException || it is TransportException || it.message == TIMED_OUT }
}

/** The host this one is reached through, or null. */
internal fun jumpHostOf(h: Host): Host? = h.jumpHostId?.takeIf { it.isNotBlank() && it != h.id }
    ?.let { Vault.host(it) ?: throw SshError("The jump host of this host no longer exists. Edit the host and choose another one.") }

/** "Password for [user]@[address]". [refused]: the server didn't accept the last one. [remember]: "Remember it" as it was set then. */
data class PasswordQuestion(val user: String, val address: String, val refused: Boolean, val remember: Boolean)
class PasswordAnswer(val password: String, val remember: Boolean)
class SignInCancelled : SshError("You cancelled the sign-in.")

/**
 * Asks for the passwords that aren't saved, or that the server refuses. One for each session: what was typed stays in memory,
 * so connecting again doesn't ask again. [ask] runs on the connection's thread and waits for the user; null means cancelled.
 * [remember] saves a password that worked, only when the user asked for that.
 */
internal class PasswordAsker(private val remember: (Host, String) -> Unit, private val ask: (PasswordQuestion) -> PasswordAnswer?) {
    private class Typed(val answer: PasswordAnswer, val way: String)
    private val typed = ConcurrentHashMap<String, Typed>()
    /** Not after the host was edited: a typed password only goes where it went before. */
    private fun early(h: Host) = typed[h.id]?.takeIf { it.way == way(h) }?.answer
    private val open = ConcurrentHashMap<String, String>()   // hosts that need no password or key, and how they were reached then
    @Volatile private var untried = false
    private var remembering = false

    /** Whether connecting to [h] works without asking for a password. */
    fun ready(h: Host): Boolean = runCatching { listOfNotNull(jumpHostOf(h), h).all { early(it) != null || hasLogin(it) || open[it.id] == way(it) } }.getOrDefault(false)

    /** A server hangs up when the answer takes too long (OpenSSH waits two minutes). True once for every answer it didn't hear: connect again and it is used. */
    fun again(): Boolean = untried.also { untried = false }

    fun forget() { typed.clear(); open.clear() }
    private fun way(h: Host): String = "${h.username}@${h.hostname}:${h.port} ${h.identityId}" + (runCatching { jumpHostOf(h) }.getOrNull()?.let { " via ${it.username}@${it.hostname}:${it.port}" } ?: "")

    /** Tries what was typed earlier and then [saved] before it asks. */
    fun logIn(c: SSHClient, h: Host, user: String, saved: String?) {
        var refused = false
        val early = early(h)
        if (early != null) { if (tryPassword(c, user, early.password)) return worked(h, early); typed.remove(h.id); refused = true }
        if (!saved.isNullOrEmpty() && saved != early?.password) { if (tryPassword(c, user, saved)) return; refused = true }
        val first = if (refused) WithNothing.REFUSED else logInWithNothing(c, user)
        if (first == WithNothing.IN) { open[h.id] = way(h); return }
        while (true) {
            val a = ask(PasswordQuestion(user, h.address, refused, remembering)) ?: throw SignInCancelled()
            typed[h.id] = Typed(a, way(h)); untried = true; remembering = a.remember
            // Its question was left unanswered, and some servers take whatever comes next for the answer. A new connection starts clean, see [again].
            if (first == WithNothing.ASKED) throw SshError("The server has to be called again.")
            if (tryPassword(c, user, a.password)) return worked(h, a)
            untried = false; typed.remove(h.id); refused = true
        }
    }
    private fun worked(h: Host, a: PasswordAnswer) { untried = false; if (a.remember) remember(h, a.password); typed[h.id] = Typed(PasswordAnswer(a.password, false), way(h)) }
    private fun tryPassword(c: SSHClient, user: String, pw: String): Boolean {
        if (!c.isConnected) throw SshError("The server closed the connection during login.")   // while the user was typing
        return try { passwordLogin(c, user, pw); true } catch (e: UserAuthException) { failIfLost(e); false }
    }
}

private const val KEYS_ONLY = "This server doesn't take a password. Edit the host and choose an SSH key."

/**
 * A "keyboard-interactive" login (RFC 4256): the server asks its own questions. Some take a password only that way, and some let
 * everyone in without a question. Without a [password], or when it isn't what the server asks for, nothing is sent and the login
 * fails. sshj's own answers are empty then, which counts as a wrong password. [sure]: a key or password was taken already, so a
 * question for the password has to say so.
 */
internal class Questions private constructor(private val answers: Answers) : AuthKeyboardInteractive(answers) {
    constructor(password: String?, sure: Boolean = false) : this(Answers(password, sure))
    /** The server asked something. */
    val asked get() = answers.asked
    /** What the server asks for besides the password. */
    val other get() = answers.other

    /** The server says how many questions there are, and sshj makes room for them before it reads them. */
    override fun handle(cmd: Message, buf: SSHPacket) {
        if (cmd == Message.USERAUTH_60) { val at = buf.rpos(); repeat(3) { buf.readString() }; val n = buf.readUInt32(); buf.rpos(at); if (n > 64) throw UserAuthException("$n questions") }
        super.handle(cmd, buf)
    }

    private class Answers(private val password: String?, private val sure: Boolean) : ChallengeResponseProvider {
        @Volatile var asked = false; @Volatile var other: String? = null
        private var answered: String? = null
        override fun getSubmethods() = emptyList<String>()
        override fun init(resource: Resource<*>?, name: String?, instruction: String?) {}
        override fun shouldRetry() = false
        override fun getResponse(prompt: String, echo: Boolean): CharArray {
            asked = true
            if (prompt == answered) throw UserAuthException("The same question again")   // the password was wrong
            if (answered != null || !isPassword(prompt, echo, sure)) { other = prompt.map { if (it.isISOControl()) ' ' else it }.joinToString("").trim().take(100); throw UserAuthException("Unknown question") }
            answered = prompt
            return (password ?: throw UserAuthException("No password")).toCharArray()
        }
    }
    companion object {
        /** A hidden question is taken for the one for the password in any language, unless it names a code. */
        fun isPassword(prompt: String, echo: Boolean, sure: Boolean): Boolean {
            val t = prompt.lowercase()
            return !echo && listOf("code", "token", "otp", "one-time", "one time", "verification", "factor", "passkey").none { it in t } && (!sure || "password" in t)
        }
    }
}

private fun unanswered(question: String) = SshError("This server asks “$question” when you sign in. NET SSH can only answer the question for your password for now.")

/** What the server still takes. It says so when it is asked for no login at all; null: that was enough to get in. */
private fun takes(c: SSHClient, user: String): Collection<String>? {
    if (c.userAuth.allowedMethods.isEmpty()) try { c.auth(user, AuthNone()); return null } catch (e: UserAuthException) { failIfLost(e) }
    return c.userAuth.allowedMethods
}

/** Logs in with a password: the plain way, then as the answer to the server's question. */
internal fun passwordLogin(c: SSHClient, user: String, pw: String) {
    val takes = takes(c, user) ?: return
    val before = c.userAuth.hadPartialSuccess()   // the key, if there is one; sshj never sets it back
    fun left() = c.userAuth.allowedMethods
    fun wantsKey(e: UserAuthException) = SshError("The server accepted the password but also wants ${if ("publickey" in left()) "an SSH key. Edit the host and choose one." else "something else, which NET SSH can't do yet."}", e)
    var plain: UserAuthException? = null; var accepted = false
    if ("password" in takes) {
        val finder = object : PasswordFinder { override fun reqPassword(r: Resource<*>?) = pw.toCharArray(); override fun shouldRetry(r: Resource<*>?) = false }
        try { c.auth(user, AuthPassword(finder)); return } catch (e: UserAuthException) { failIfLost(e); plain = e; accepted = "password" !in left() || !before && c.userAuth.hadPartialSuccess() }
    }
    // Also after a refused password: a server that wants a code on top may take both only as answers.
    if ("keyboard-interactive" !in left()) throw plain?.let { if (accepted) wantsKey(it) else it } ?: SshError(KEYS_ONLY)
    val q = Questions(pw, accepted)
    try { c.auth(user, q) } catch (e: UserAuthException) {
        failIfLost(e)
        throw q.other?.let(::unanswered) ?: when {
            accepted && !q.asked || !accepted && !before && c.userAuth.hadPartialSuccess() -> wantsKey(e)
            q.asked || plain != null -> e
            else -> SshError(KEYS_ONLY, e)   // many servers list questions and then refuse without asking one
        }
    }
}

/** What came of trying without a password. ASKED: its question for one was left open, so this connection is of no more use. */
internal enum class WithNothing { IN, REFUSED, ASKED }

/** Some servers, such as public relays, let everyone in. Throws when a password is no use either. */
internal fun logInWithNothing(c: SSHClient, user: String): WithNothing {
    val takes = takes(c, user) ?: return WithNothing.IN; val q = Questions(null)
    if ("password" in takes) return WithNothing.REFUSED   // and no need to call twice
    if ("keyboard-interactive" in takes) try { c.auth(user, q); return WithNothing.IN } catch (e: UserAuthException) { failIfLost(e) }
    q.other?.let { throw unanswered(it) }
    if (!q.asked) throw SshError(KEYS_ONLY)
    return WithNothing.ASKED
}

private fun savedPassword(h: Host) = Credentials.source.get(h.passwordAccount)?.ifEmpty { null } ?: Vault.identity(h.identityId)?.let { Credentials.source.get(it.passwordAccount) }
private fun hasLogin(h: Host) = Vault.key(h.keyId?.ifBlank { null } ?: Vault.identity(h.identityId)?.keyId)?.let { Credentials.source.get(it.secretAccount) } != null || !savedPassword(h).isNullOrEmpty()

/** Key first, then the password: the saved one, or with an [asker] the one the user types. Throws [SshError] saying what was tried. */
internal fun logIn(c: SSHClient, h: Host, asker: PasswordAsker? = null) {
    val login = Vault.identity(h.identityId)   // made on an iPhone, iPad or Mac; the host's own fields come first
    val user = h.username.ifBlank { login?.username.orEmpty() }.trim(); val keyId = h.keyId?.ifBlank { null } ?: login?.keyId
    if (user.isEmpty()) throw SshError("No username set for ${h.title}.")
    val key = Vault.key(keyId); val pw = savedPassword(h)
    if (key == null && pw.isNullOrEmpty()) {
        if (!keyId.isNullOrBlank()) throw SshError("The key chosen for this host no longer exists. Edit the host and choose another one.")
        if (asker == null) { if (logInWithNothing(c, user) == WithNothing.IN) return; throw SshError("No password or key set for this host.") }
    }
    var keyProblem: String? = null; var half = false
    if (key != null) try { c.authPublickey(user, savedKey(key)); return } catch (e: SshError) { keyProblem = e.message } catch (e: UserAuthException) {
        failIfLost(e); half = c.userAuth.hadPartialSuccess(); keyProblem = if (half) "The server accepted the key but also wants a password." else "The server did not accept the key."
        // Also for a relay that lets everyone in, whatever the key.
        if (!half && pw.isNullOrEmpty() && "keyboard-interactive" in c.userAuth.allowedMethods) { val q = Questions(null); try { c.auth(user, q); return } catch (e: UserAuthException) { failIfLost(e); q.other?.let { throw unanswered(it) } } }
    }
    if (asker != null && (key == null || half || !pw.isNullOrEmpty())) return asker.logIn(c, h, user, pw)
    if (pw.isNullOrEmpty()) throw SshError("Login failed. $keyProblem No password is saved for this host.")
    try { passwordLogin(c, user, pw) } catch (e: UserAuthException) {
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
    Credentials.source.get(k.secretAccount) ?: throw SshError("The private key \"${k.label}\" is missing on this device. Import it again."), Credentials.source.get(k.passphraseAccount))
