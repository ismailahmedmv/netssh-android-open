package com.picad.netssh

// Logging in and explaining what went wrong. One source for the Android and the Windows app, so no Android imports here.

import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.DisconnectReason
import net.schmizz.sshj.connection.channel.OpenFailException
import net.schmizz.sshj.transport.TransportException
import net.schmizz.sshj.userauth.UserAuthException
import net.schmizz.sshj.userauth.method.AuthNone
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
    private val typed = ConcurrentHashMap<String, PasswordAnswer>()
    @Volatile private var untried = false
    private var remembering = false

    /** Whether connecting to [h] works without asking for a password. */
    fun ready(h: Host): Boolean = runCatching { listOfNotNull(jumpHostOf(h), h).all { typed.containsKey(it.id) || hasLogin(it) } }.getOrDefault(false)

    /** A server hangs up when the answer takes too long (OpenSSH waits two minutes). True once for every answer it didn't hear: connect again and it is used. */
    fun again(): Boolean = untried.also { untried = false }

    fun forget() = typed.clear()

    /** Tries what was typed earlier and then [saved] before it asks. */
    fun logIn(c: SSHClient, h: Host, user: String, saved: String?) {
        var refused = false
        val early = typed[h.id]
        if (early != null) { if (tryPassword(c, user, early.password)) return worked(h, early); typed.remove(h.id); refused = true }
        if (!saved.isNullOrEmpty() && saved != early?.password) { if (tryPassword(c, user, saved)) return; refused = true }
        // Asking for no login at all makes the server say what it takes.
        if (!refused) try { c.auth(user, AuthNone()); return } catch (e: UserAuthException) { failIfLost(e) }
        while (true) {
            if (c.userAuth.allowedMethods.none { it == "password" || it == "keyboard-interactive" }) throw SshError("This server doesn't take a password. Edit the host and choose an SSH key.")
            val a = ask(PasswordQuestion(user, h.address, refused, remembering)) ?: throw SignInCancelled()
            typed[h.id] = a; untried = true; remembering = a.remember
            if (tryPassword(c, user, a.password)) return worked(h, a)
            untried = false; typed.remove(h.id); refused = true
        }
    }
    private fun worked(h: Host, a: PasswordAnswer) { untried = false; if (a.remember) remember(h, a.password); typed[h.id] = PasswordAnswer(a.password, false) }
    private fun tryPassword(c: SSHClient, user: String, pw: String): Boolean {
        if (!c.isConnected) throw SshError("The server closed the connection during login.")   // while the user was typing
        return try { c.authPassword(user, pw); true } catch (e: UserAuthException) { failIfLost(e); false }
    }
}

private fun savedPassword(h: Host) = Credentials.source.get(h.passwordAccount)?.ifEmpty { null } ?: Vault.identity(h.identityId)?.let { Credentials.source.get(it.passwordAccount) }
private fun hasLogin(h: Host) = Vault.key(h.keyId?.ifBlank { null } ?: Vault.identity(h.identityId)?.keyId)?.let { Credentials.source.get(it.secretAccount) } != null || !savedPassword(h).isNullOrEmpty()

/** Key first, then the password: the saved one, or with an [asker] the one the user types. Throws [SshError] saying what was tried. */
internal fun logIn(c: SSHClient, h: Host, asker: PasswordAsker? = null) {
    val login = Vault.identity(h.identityId)   // made on an iPhone, iPad or Mac; the host's own fields come first
    val user = h.username.ifBlank { login?.username.orEmpty() }.trim(); val keyId = h.keyId?.ifBlank { null } ?: login?.keyId
    if (user.isEmpty()) throw SshError("No username set for ${h.title}.")
    val key = Vault.key(keyId); val pw = savedPassword(h)
    if (key == null && pw.isNullOrEmpty() && (asker == null || !keyId.isNullOrBlank()))
        throw SshError(if (keyId.isNullOrBlank()) "No password or key set for this host." else "The key chosen for this host no longer exists. Edit the host and choose another one.")
    var keyProblem: String? = null; var half = false
    if (key != null) try { c.authPublickey(user, savedKey(key)); return } catch (e: SshError) { keyProblem = e.message } catch (e: UserAuthException) {
        failIfLost(e); half = c.userAuth.hadPartialSuccess(); keyProblem = if (half) "The server accepted the key but also wants a password." else "The server did not accept the key."
    }
    if (asker != null && (key == null || half || !pw.isNullOrEmpty())) return asker.logIn(c, h, user, pw)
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
    Credentials.source.get(k.secretAccount) ?: throw SshError("The private key \"${k.label}\" is missing on this device. Import it again."), Credentials.source.get(k.passphraseAccount))
