package com.picad.netssh

// Logging in and explaining what went wrong. One source for the Android and the Windows app, so no Android imports here.

import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.channel.OpenFailException
import net.schmizz.sshj.transport.TransportException
import net.schmizz.sshj.userauth.UserAuthException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeoutException

/** Where passwords, private keys and passphrases come from. Tests replace it. */
internal fun interface CredentialSource { fun get(account: String): String? }
internal object Credentials { @Volatile var source = CredentialSource { Secrets.get(it) } }

/** A failure whose message is already a sentence for the user. */
class SshError(message: String, cause: Throwable? = null) : IOException(message, cause)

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

/** The host this one is reached through, or null. */
internal fun jumpHostOf(h: Host): Host? = h.jumpHostId?.takeIf { it.isNotBlank() && it != h.id }
    ?.let { Vault.host(it) ?: throw SshError("The jump host of this host no longer exists. Edit the host and choose another one.") }

/** Key first, then the saved password. Throws [SshError] saying what was tried. */
internal fun logIn(c: SSHClient, h: Host) {
    val login = Vault.identity(h.identityId)   // made on an iPhone, iPad or Mac; the host's own fields come first
    val user = h.username.ifBlank { login?.username.orEmpty() }.trim(); val keyId = h.keyId?.ifBlank { null } ?: login?.keyId
    if (user.isEmpty()) throw SshError("No username set for ${h.title}.")
    val key = Vault.key(keyId); val pw = Credentials.source.get(h.passwordAccount)?.ifEmpty { null } ?: login?.let { Credentials.source.get(it.passwordAccount) }
    if (key == null && pw.isNullOrEmpty())
        throw SshError(if (keyId.isNullOrBlank()) "No password or key set for this host." else "The key chosen for this host no longer exists. Edit the host and choose another one.")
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
    Credentials.source.get(k.secretAccount) ?: throw SshError("The private key \"${k.label}\" is missing on this device. Import it again."), Credentials.source.get(k.passphraseAccount))
