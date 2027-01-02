package com.picad.netssh

import net.schmizz.sshj.userauth.UserAuthException
import java.util.Base64

/** One-tap "add my public key to the server": logs in (usually with the password), appends the key to
 *  ~/.ssh/authorized_keys with correct permissions (skipping duplicates), then verifies that key login works. */
object KeyInstaller {
    /** [message]: a sentence for the user. [verified]: a new login with the key worked, so the host can safely use it from now on. */
    data class Installed(val message: String, val verified: Boolean)

    private val types = setOf("ssh-ed25519", "ssh-rsa", "ecdsa-sha2-nistp256", "ecdsa-sha2-nistp384", "ecdsa-sha2-nistp521", "sk-ssh-ed25519@openssh.com", "sk-ecdsa-sha2-nistp256@openssh.com")

    /** "type base64" and a harmless comment. It goes into a shell command, so only a real key with known characters passes. */
    internal fun checked(publicKey: String): Pair<String, String> {
        val bad = SshError("This key has no valid public key. Delete it and import it again.")
        val line = publicKey.trim(); val parts = line.split(' ', limit = 3)
        if (line.any { it.isISOControl() } || parts.size < 2 || parts[0] !in types || !Regex("[A-Za-z0-9+/]{60,}={0,2}").matches(parts[1])) throw bad
        val blob = runCatching { Base64.getDecoder().decode(parts[1]) }.getOrElse { throw bad }
        val name = parts[0].toByteArray()   // the blob starts with the length and name of its type
        if (!blob.copyOf(4 + name.size).contentEquals(byteArrayOf(0, 0, 0, name.size.toByte()) + name)) throw bad
        return "${parts[0]} ${parts[1]}" to parts.getOrElse(2) { "" }.replace(Regex("[^A-Za-z0-9@._ -]"), "_").trim().take(100)
    }

    /** Run by sh whatever the user's login shell is. The key is the only thing put in, and it has no quotes, $, ` or \. */
    internal fun command(key: String, comment: String) = "sh -c '" +
        "umask 077; f=~/.ssh/authorized_keys; mkdir -p ~/.ssh && touch \"\$f\" && chmod 700 ~/.ssh && chmod 600 \"\$f\" || exit 1; " +
        "if grep -v \"^[[:space:]]*#\" \"\$f\" | grep -qF \"$key\"; then echo NETSSH_EXISTS; exit 0; fi; " +
        "if [ -n \"\$(tail -c 1 \"\$f\")\" ]; then echo >> \"\$f\"; fi; " +   // a last line without a line end would swallow the key
        "printf \"%s\\n\" \"${"$key $comment".trim()}\" >> \"\$f\" && echo NETSSH_ADDED; " +
        "restorecon -F ~/.ssh \"\$f\" >/dev/null 2>&1; exit 0'"

    /** Logs in with [password], or if it is empty like any connection to this host: its own key first, then the saved password.
     *  Blocks; call it on a background thread. Throws [SshError] with a sentence for the user when it failed. */
    fun install(h: Host, username: String, password: String, key: SshKey): Installed {
        val (line, comment) = checked(key.publicKey)
        val target = h.copy(username = username.trim())
        if (target.username.isEmpty()) throw SshError("Enter the username.")
        if (password.isEmpty() && Vault.key(h.keyId) == null && h.identityId == null && Credentials.source.get(h.passwordAccount).isNullOrEmpty()) throw SshError("Enter the server password.")
        try {
            val out = SshLink(target).use { link ->
                val c = link.connect { c ->
                    if (password.isEmpty()) logIn(c, target)
                    else try { passwordLogin(c, target.username, password) } catch (e: UserAuthException) { failIfLost(e); throw SshError("Login failed. Check the username and password.", e) }
                }
                val limit = later(30_000) { link.close() }
                try { c.startSession().use { it.exec(command(line, comment)).inputStream.bufferedReader().readText() } } finally { limit.cancel(false) }
            }
            if ("NETSSH_" !in out) throw SshError("The server did not accept the key (is this a standard OpenSSH server?).")
            // A fresh connection, with this key only.
            val works = runCatching { SshLink(target).use { l -> l.connect { it.authPublickey(target.username, savedKey(key)) } } }.isSuccess
            return Installed((if ("NETSSH_EXISTS" in out) "The key was already on the server. " else "Key added to ~/.ssh/authorized_keys. ") +
                if (works) "Key login verified ✓" else "Could not verify key login. The server may not allow public-key authentication.", works)
        } catch (e: SshError) { throw e } catch (e: Exception) { throw SshError(friendlySshError(e), e) }
    }
}
