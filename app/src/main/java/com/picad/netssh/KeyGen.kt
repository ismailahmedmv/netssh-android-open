package com.picad.netssh

import com.hierynomus.sshj.common.KeyDecryptionFailedException
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.KeyType
import net.schmizz.sshj.userauth.keyprovider.KeyProvider
import net.schmizz.sshj.userauth.password.PasswordFinder
import net.schmizz.sshj.userauth.password.Resource
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.util.PrivateKeyFactory
import org.bouncycastle.openssl.PEMParser
import org.bouncycastle.openssl.jcajce.JceOpenSSLPKCS8DecryptorProviderBuilder
import org.bouncycastle.pkcs.PKCS8EncryptedPrivateKeyInfo
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.math.BigInteger
import java.security.KeyPair
import java.security.MessageDigest
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.RSAPrivateCrtKey
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.util.Base64

object KeyGen {
    data class Generated(val privatePem: String, val publicKey: String)
    /** [privateKey] and [passphrase] are what to save: RSA and Ed25519 keys in OpenSSH format, because the iPhone app reads nothing else.
     *  A key that had to be converted needs no passphrase any more (null). It is stored encrypted, next to where the passphrase would be. */
    data class Imported(val type: String, val publicKey: String, val privateKey: String, val passphrase: String?)
    /** The key is encrypted, and the passphrase is missing or wrong. The message says which. */
    class PassphraseNeeded(message: String) : Exception(message)

    private fun DataOutputStream.str(b: ByteArray) { writeInt(b.size); write(b) }
    private fun DataOutputStream.str(s: String) = str(s.toByteArray())
    private fun b64(b: ByteArray) = Base64.getEncoder().encodeToString(b)
    private fun oneLine(s: String) = s.map { if (it.isISOControl()) ' ' else it }.joinToString("").trim()

    /** New Ed25519 key in OpenSSH format. */
    fun ed25519(comment: String): Generated {
        val note = oneLine(comment)
        val g = Ed25519KeyPairGenerator(); g.init(Ed25519KeyGenerationParameters(SecureRandom()))
        val kp = g.generateKeyPair()
        val pub = (kp.public as Ed25519PublicKeyParameters).encoded
        val seed = (kp.private as Ed25519PrivateKeyParameters).encoded
        val pubBlob = ByteArrayOutputStream().also { DataOutputStream(it).apply { str("ssh-ed25519"); str(pub) } }.toByteArray()
        return Generated(openSsh(pubBlob, note) { str("ssh-ed25519"); str(pub); str(seed + pub) }, "ssh-ed25519 ${b64(pubBlob)} $note".trim())
    }

    /** The text of an OpenSSH private key file without a passphrase. */
    private fun openSsh(pubBlob: ByteArray, note: String, fields: DataOutputStream.() -> Unit): String {
        val check = SecureRandom().nextInt()
        val priv = ByteArrayOutputStream(); DataOutputStream(priv).apply {
            writeInt(check); writeInt(check); fields(); str(note)
            var i = 1; while (priv.size() % 8 != 0) write(i++)
        }
        val all = ByteArrayOutputStream(); DataOutputStream(all).apply {
            write("openssh-key-v1".toByteArray()); write(0); str("none"); str("none"); str(ByteArray(0)); writeInt(1); str(pubBlob); str(priv.toByteArray())
        }
        return "-----BEGIN OPENSSH PRIVATE KEY-----\n${b64(all.toByteArray()).chunked(70).joinToString("\n")}\n-----END OPENSSH PRIVATE KEY-----\n"
    }

    private fun openSsh(k: Ed25519PrivateKeyParameters, note: String = ""): String {
        val raw = k.generatePublicKey().encoded
        val blob = ByteArrayOutputStream().also { DataOutputStream(it).apply { str("ssh-ed25519"); str(raw) } }.toByteArray()
        return openSsh(blob, note) { str("ssh-ed25519"); str(raw); str(k.encoded + raw) }
    }

    /** Null for ECDSA, which the iPhone app can't use in any format. */
    private fun toOpenSsh(key: KeyProvider, note: String): String? {
        val pub = key.public; val priv = key.private; val blob = Buffer.PlainBuffer().putPublicKey(pub).compactData
        return when {
            pub is RSAPublicKey && priv is RSAPrivateKey -> {
                val n = pub.modulus; val e = pub.publicExponent; val d = priv.privateExponent
                val p = (priv as? RSAPrivateCrtKey)?.primeP ?: factor(n, e, d); val q = n / p
                openSsh(blob, note) { str("ssh-rsa"); for (x in listOf(n, e, d, q.modInverse(p), p, q)) str(x.toByteArray()) }
            }
            KeyType.fromKey(pub) == KeyType.ED25519 -> {
                openSsh(PrivateKeyFactory.createKey(priv.encoded) as Ed25519PrivateKeyParameters, note)
            }
            else -> null
        }
    }

    /** One prime of an RSA key. PuTTY files are read without their primes. */
    private fun factor(n: BigInteger, e: BigInteger, d: BigInteger): BigInteger {
        val one = BigInteger.ONE; val k = e * d - one; val s = k.lowestSetBit; val r = k.shiftRight(s); val random = SecureRandom()
        repeat(200) {                                             // each round finds it at least half of the time
            var x = BigInteger(n.bitLength() - 1, random).modPow(r, n)
            repeat(s) {
                val y = x.modPow(BigInteger.valueOf(2), n)
                if (y == one && x != one && x != n - one) return (x - one).gcd(n)
                x = y
            }
        }
        throw SshError("This RSA key could not be read. It may be damaged.")
    }

    /** Type and "SHA256:..." as ssh-keygen shows them. */
    fun fingerprint(key: PublicKey): Pair<String, String> {
        val blob = Buffer.PlainBuffer().putPublicKey(key).compactData
        return KeyType.fromKey(key).toString() to "SHA256:" + b64(MessageDigest.getInstance("SHA-256").digest(blob)).trimEnd('=')
    }

    fun publicKeyLine(key: PublicKey, comment: String): String =
        "${KeyType.fromKey(key)} ${b64(Buffer.PlainBuffer().putPublicKey(key).compactData)} ${oneLine(comment)}".trim()

    /** Checks a private key the user pasted or opened (OpenSSH, PEM or PuTTY) and returns what to save about it.
     *  Throws [PassphraseNeeded] or [SshError], both with a sentence for the user. */
    fun importKey(privateKey: String, passphrase: String? = null, comment: String = ""): Imported {
        val key = load(privateKey, passphrase); val pub = key.public
        val text = cleaned(privateKey); val pass = passphrase?.ifEmpty { null }
        val converted = if (text.startsWith("-----BEGIN OPENSSH")) null else toOpenSsh(key, oneLine(comment))
        return Imported(KeyType.fromKey(pub).toString(), publicKeyLine(pub, comment), converted ?: text, if (converted == null) pass else null)
    }

    /** sshj can't read Ed25519 keys as openssl writes them. Null for every other key, and if the passphrase is wrong. */
    private fun ed25519FromPkcs8(text: String, passphrase: String?): String? = if (!Regex("^-----BEGIN (ENCRYPTED )?PRIVATE KEY-----").containsMatchIn(text)) null else runCatching {
        val info = when (val o = PEMParser(text.reader()).readObject()) {
            is PrivateKeyInfo -> o
            is PKCS8EncryptedPrivateKeyInfo -> o.decryptPrivateKeyInfo(JceOpenSSLPKCS8DecryptorProviderBuilder().build(passphrase.orEmpty().toCharArray()))
            else -> null
        }
        (PrivateKeyFactory.createKey(info) as? Ed25519PrivateKeyParameters)?.let(::openSsh)
    }.getOrNull()

    private fun cleaned(privateKey: String) = privateKey.replace("\uFEFF", "").replace("\r\n", "\n")
        .replace(Regex("-----BEGIN EC PARAMETERS-----[^-]*-----END EC PARAMETERS-----"), "").trim() + "\n"   // openssl puts this before the key

    /** Reads and decrypts a private key, so every problem with it shows up here and not in the middle of a login. */
    internal fun load(privateKey: String, passphrase: String?): KeyProvider {
        var text = cleaned(privateKey)
        if (text.isBlank()) throw SshError("The key is empty.")
        if (Regex("^(ssh-|ecdsa-|sk-|---- BEGIN SSH2 PUBLIC|-----BEGIN [A-Z ]*PUBLIC)").containsMatchIn(text)) throw SshError("This is a public key. Choose the private key file, usually the one without .pub.")
        if (!text.startsWith("-----BEGIN") && !text.startsWith("PuTTY-User-Key-File-")) throw SshError("This is not a private key. Use a key in OpenSSH, PEM or PuTTY format.")
        val finder = if (passphrase.isNullOrEmpty()) null else object : PasswordFinder {
            override fun reqPassword(r: Resource<*>?) = passphrase.toCharArray()   // a fresh copy: sshj wipes it
            override fun shouldRetry(r: Resource<*>?) = false
        }
        ed25519FromPkcs8(text, passphrase)?.let { text = it }
        try {
            val p = SSHClient(DefaultConfig()).loadKeys(text, null, finder)
            val pair = KeyPair(p.public, p.private)
            if (pair.private == null || pair.public == null || KeyType.fromKey(pair.public) == KeyType.UNKNOWN) throw SshError("This kind of key is not supported. Use Ed25519, ECDSA or RSA.")
            return SSHClient(DefaultConfig()).loadKeys(pair)
        } catch (e: SshError) { throw e } catch (e: Exception) {
            val encrypted = generateSequence<Throwable>(e) { it.cause }.take(10).any { it is KeyDecryptionFailedException } ||
                "ENCRYPTED" in text || Regex("(?m)^Encryption: (?!none)").containsMatchIn(text)
            if (encrypted) throw PassphraseNeeded(if (finder == null) "This key is protected. Enter its passphrase." else "Wrong passphrase for this key.")
            throw SshError("This key could not be read. It may be damaged or of a kind that is not supported. Use an Ed25519, ECDSA or RSA key.", e)
        }
    }
}
