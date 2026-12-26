package com.picad.netssh

import android.util.Base64
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.KeyType
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.security.PublicKey
import java.security.SecureRandom

object KeyGen {
    data class Generated(val privatePem: String, val publicKey: String)

    private fun DataOutputStream.str(b: ByteArray) { writeInt(b.size); write(b) }
    private fun DataOutputStream.str(s: String) = str(s.toByteArray())

    /** New Ed25519 key in OpenSSH format. */
    fun ed25519(comment: String): Generated {
        val g = Ed25519KeyPairGenerator(); g.init(Ed25519KeyGenerationParameters(SecureRandom()))
        val kp = g.generateKeyPair()
        val pub = (kp.public as Ed25519PublicKeyParameters).encoded
        val seed = (kp.private as Ed25519PrivateKeyParameters).encoded
        val pubBlob = ByteArrayOutputStream().also { DataOutputStream(it).apply { str("ssh-ed25519"); str(pub) } }.toByteArray()
        val check = SecureRandom().nextInt()
        val priv = ByteArrayOutputStream(); DataOutputStream(priv).apply {
            writeInt(check); writeInt(check); str("ssh-ed25519"); str(pub); str(seed + pub); str(comment)
            var i = 1; while (priv.size() % 8 != 0) write(i++)
        }
        val all = ByteArrayOutputStream(); DataOutputStream(all).apply {
            write("openssh-key-v1".toByteArray()); write(0); str("none"); str("none"); str(ByteArray(0)); writeInt(1); str(pubBlob); str(priv.toByteArray())
        }
        val b64 = Base64.encodeToString(all.toByteArray(), Base64.NO_WRAP).chunked(70).joinToString("\n")
        return Generated("-----BEGIN OPENSSH PRIVATE KEY-----\n$b64\n-----END OPENSSH PRIVATE KEY-----\n",
            "ssh-ed25519 " + Base64.encodeToString(pubBlob, Base64.NO_WRAP) + " " + comment)
    }

    fun fingerprint(key: PublicKey): Pair<String, String> {
        val blob = Buffer.PlainBuffer().putPublicKey(key).compactData
        val fp = Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(blob), Base64.NO_WRAP).trimEnd('=')
        return KeyType.fromKey(key).toString() to "SHA256:$fp"
    }

    fun publicKeyLine(key: PublicKey, comment: String): String {
        val blob = Buffer.PlainBuffer().putPublicKey(key).compactData
        return KeyType.fromKey(key).toString() + " " + Base64.encodeToString(blob, Base64.NO_WRAP) + " " + comment
    }
}
