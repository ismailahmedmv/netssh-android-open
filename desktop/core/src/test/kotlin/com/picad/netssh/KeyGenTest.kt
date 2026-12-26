package com.picad.netssh

import org.junit.Test
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyEncryptionContext
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyPairResourceWriter
import org.bouncycastle.openssl.PKCS8Generator
import org.bouncycastle.openssl.jcajce.JcaPEMWriter
import org.bouncycastle.openssl.jcajce.JcaPKCS8Generator
import org.bouncycastle.openssl.jcajce.JceOpenSSLPKCS8EncryptorBuilder
import java.io.ByteArrayOutputStream
import java.io.StringWriter
import java.security.KeyPair
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** A throwaway Ed25519 key made outside this app, with passphrase "påss word". */
val lockedKey = """-----BEGIN OPENSSH PRIVATE KEY-----
b3BlbnNzaC1rZXktdjEAAAAACmFlczI1Ni1jdHIAAAAGYmNyeXB0AAAAGAAAABBw
HGtod14digUuwOGpBDF7AAAAEAAAAAEAAAAzAAAAC3NzaC1lZDI1NTE5AAAAIIyQ
SE0ten87ClW2aAy14FSW0Bvuqg8ZmBARhTCUrvJ2AAAAkBW5RcrQQmiIOYNQqaz0
a+fGjnhg9UgPdj05nCOR9m/FpNvN6A82o9pV4Jkqi8O+rr87NsuEhPfr5WQWZwbP
tBlLgxVlsRr2XsEGz6wiVseANDZtNuvPcExSTfdRXZ7Bw0sweMpRrb3EJnQ06I3S
BsRbmbak+9atoSBKPJGI01j37lWtnVeZ2/fevzKlmBrHaA==
-----END OPENSSH PRIVATE KEY-----"""
const val LOCKED_PUB = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIIyQSE0ten87ClW2aAy14FSW0Bvuqg8ZmBARhTCUrvJ2"

fun pkcs8(p: KeyPair, pass: String? = null) = StringWriter().also { w -> JcaPEMWriter(w).use { it.writeObject(JcaPKCS8Generator(p.private,
    pass?.let { JceOpenSSLPKCS8EncryptorBuilder(PKCS8Generator.AES_256_CBC).setPassword(it.toCharArray()).build() })) } }.toString()
/** As ssh-keygen writes it. */
fun openssh(p: KeyPair, pass: String? = null) = ByteArrayOutputStream().also { OpenSSHKeyPairResourceWriter.INSTANCE.writePrivateKey(p, "me@pc",
    pass?.let { OpenSSHKeyEncryptionContext().apply { password = it; cipherType = "256" } }, it) }.toString()

/** What an import must find out about a key. */
data class Found(val type: String, val publicKey: String)
fun find(text: String, pass: String? = null, comment: String = "") = KeyGen.importKey(text, pass, comment).let { k ->
    // What gets saved must open again by itself, and in the format the iPhone reads.
    assertEquals(k.publicKey, KeyGen.importKey(k.privateKey, k.passphrase, comment).publicKey)
    if (!k.type.startsWith("ecdsa")) assertTrue(k.privateKey.startsWith("-----BEGIN OPENSSH PRIVATE KEY-----"), k.privateKey.lines()[0])
    Found(k.type, k.publicKey)
}

class KeyGenTest {
    @Test fun generatedKeyReadsBack() {
        val g = KeyGen.ed25519("me@\npc")
        assertEquals(1, g.publicKey.lines().size)
        assertEquals(Found("ssh-ed25519", g.publicKey), find(g.privatePem, null, "me@ pc"))
        assertEquals(g.publicKey, KeyGen.importKey("\uFEFF\n" + g.privatePem.replace("\n", "\r\n"), "", "me@ pc").publicKey)
    }

    @Test fun importsRsaAndEcdsa() {
        for ((pair, type) in listOf(rsaPair() to "ssh-rsa", ecPair() to "ecdsa-sha2-nistp256")) {
            val want = Found(type, KeyGen.publicKeyLine(pair.public, "c")); val rsa = type == "ssh-rsa"
            val classic = StringWriter().also { w -> JcaPEMWriter(w).use { it.writeObject(pair) } }.toString()   // BEGIN RSA PRIVATE KEY
            // Java leaves the public half out of ECDSA keys in PEM, unlike openssl, so those are tested below.
            for (text in listOfNotNull(openssh(pair), if (rsa) classic else null, if (rsa) pkcs8(pair) else null)) assertEquals(want, find(text, null, "c"), text.lines()[0])
            for (text in listOfNotNull(openssh(pair, "secret"), if (rsa) pkcs8(pair, "secret") else null)) {
                assertEquals(want, find(text, "secret", "c")); passphraseErrors(text)
            }
        }
    }

    /** The same throwaway key in every form openssl writes it. */
    @Test fun importsOpensslEcdsa() {
        val want = Found("ecdsa-sha2-nistp256", "ecdsa-sha2-nistp256 AAAAE2VjZHNhLXNoYTItbmlzdHAyNTYAAAAIbmlzdHAyNTYAAABBBLhHBPN4G++xGHTw9t3D/X+WB5VFYI4qSu2jexv7gHzZxXLnHUg+X8J3jvIBR/WSxJvPHUCt7rXadMtOWNw6kyU=")
        for (text in listOf("""-----BEGIN EC PARAMETERS-----
BggqhkjOPQMBBw==
-----END EC PARAMETERS-----
-----BEGIN EC PRIVATE KEY-----
MHcCAQEEIFaoGy3aUsNzthxFooE7abLlQKJBbxpl90sggM4SgpqboAoGCCqGSM49
AwEHoUQDQgAEuEcE83gb77EYdPD23cP9f5YHlUVgjipK7aN7G/uAfNnFcucdSD5f
wneO8gFH9ZLEm88dQK3utdp0y05Y3DqTJQ==
-----END EC PRIVATE KEY-----""", """-----BEGIN PRIVATE KEY-----
MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgVqgbLdpSw3O2HEWi
gTtpsuVAokFvGmX3SyCAzhKCmpuhRANCAAS4RwTzeBvvsRh08Pbdw/1/lgeVRWCO
Kkrto3sb+4B82cVy5x1IPl/Cd47yAUf1ksSbzx1Are612nTLTljcOpMl
-----END PRIVATE KEY-----""")) assertEquals(want, find(text))
        for (text in listOf("""-----BEGIN EC PRIVATE KEY-----
Proc-Type: 4,ENCRYPTED
DEK-Info: AES-256-CBC,DEF11CF9E1812BA25265F371DAB638C6

7HzDOhh8ehpoerlC9Qg4jcf/OzS7XTnGWP9g8AFQYwz0N+jFgINml4wy0qy3VQnw
9aEfZv7N2e67UR8FKwwsBSFB0++4xuykUby3wXKCJv1l375r0/KUz2vvDRI4eiLc
TBhHSK9FuuFaY9owj9OkoJ9rEbzHi/jhorHGPtpcRtw=
-----END EC PRIVATE KEY-----""", """-----BEGIN ENCRYPTED PRIVATE KEY-----
MIHsMFcGCSqGSIb3DQEFDTBKMCkGCSqGSIb3DQEFDDAcBAiDdcgUndXLAgICCAAw
DAYIKoZIhvcNAgkFADAdBglghkgBZQMEASoEEESVg4rWGvwYOob393M2crMEgZBx
H9XGFJ/abMVS72ngn3W7vCW6ZTZYEeMIpaIYkaHvcmTHIQSgUGZwFk0IjnT81n96
b6yTxH9ORsv4ygLr17NFyks32qhknZxOeFPoJnoZcQcUXp+gBAdd0y18TXzwsiY0
M9JXFwY5mQvOmUdcRMi7hzO8Tqnp5jho0M7mnvwJkJO33Ll+T2lGK2Q7Jq7EK0w=
-----END ENCRYPTED PRIVATE KEY-----""")) { assertEquals(want, find(text, "secret")); passphraseErrors(text) }
    }

    private fun passphraseErrors(text: String) {
        assertTrue("Enter its passphrase" in assertFailsWith<KeyGen.PassphraseNeeded> { KeyGen.importKey(text) }.message!!)
        assertTrue("Wrong" in assertFailsWith<KeyGen.PassphraseNeeded> { KeyGen.importKey(text, "nope") }.message!!)
    }

    @Test fun convertedKeysMatchTheOriginal() {
        val rsa = rsaPair(); val k = KeyGen.importKey(pkcs8(rsa, "secret"), "secret"); assertEquals(null, k.passphrase)
        val sshd = org.apache.sshd.common.util.security.SecurityUtils.loadKeyPairIdentities(null, null, k.privateKey.byteInputStream(), null).single()   // another program's reader
        assertEquals(rsa.private, sshd.private)
        assertEquals("secret", KeyGen.importKey(openssh(rsa, "secret"), "secret").passphrase)   // already OpenSSH: kept as it is
    }

    /** Throwaway keys from puttygen; the second has the passphrase "secret". */
    @Test fun importsPutty() {
        val rsa = """PuTTY-User-Key-File-3: ssh-rsa
Encryption: none
Comment: t
Public-Lines: 4
AAAAB3NzaC1yc2EAAAADAQABAAAAgQCSzzbzRon2d5s+ZEddN+3GMNSQg6m2WNjR
PCjX9kEXxUxpSvgtnpuGtUcIj8dHB0c7okIGLy/cSsNR+NWyH8Qv2ikcRZU9s6kj
9+B9TM3hll1JNtqLFTnqYS1ZHGS7NbV0hqSwXE3USC6v1QzudMg7i8eZcftP43iw
K8yfWYsfUQ==
Private-Lines: 8
AAAAgH/YQUMDB3uBVsizbM4JuV8hAMrETVNE9bLnz62Zfb/kiZEbvxmDCG77h9s1
0dTRyr9solBeYTBWTtcgeX9/WEj33TkoGrGle7EdMld2uBFTsSk68BSuZI2tR5Rr
TXo8bDHmpj3SBsICILiQ889N1uWjVMO/ezM7w3vNrxwAobERAAAAQQDqQTgdv1e2
OgLWnm/yJ4PNEi1JgYkJ9uh8PlryKuowuYOpRbSNMn9I8jDmR56a3S3lv5PA0cvA
A7jOIJdAzJpVAAAAQQCgb/aKcIdNQlCv6tNva6UGGmCf0QS+Ak09hhj0JuOfMtNi
w63+0on0eyAvGP6wi9R6YTgGOT59eLWQtukkdSUNAAAAQDVJ/1aLXXkO4mAdOR2m
b/Lihch67uz//KFx+TyUConGYRG2OBQ7AfVIjha3hT1kxWdlJ1kJlPkw2gWmsGEb
iaY=
Private-MAC: 8fa07f02cad81c88ffe5c301c67e582ab26d21c70982014bb5979391be87594c"""
        val pub = "ssh-rsa AAAAB3NzaC1yc2EAAAADAQABAAAAgQCSzzbzRon2d5s+ZEddN+3GMNSQg6m2WNjRPCjX9kEXxUxpSvgtnpuGtUcIj8dHB0c7okIGLy/cSsNR+NWyH8Qv2ikcRZU9s6kj9+B9TM3hll1JNtqLFTnqYS1ZHGS7NbV0hqSwXE3USC6v1QzudMg7i8eZcftP43iwK8yfWYsfUQ== t"
        assertEquals(Found("ssh-rsa", pub), find(rsa, null, "t"))
        val locked = """PuTTY-User-Key-File-3: ssh-ed25519
Encryption: aes256-cbc
Comment: t
Public-Lines: 2
AAAAC3NzaC1lZDI1NTE5AAAAIJP1xrrRibvsnM1UGnURAhSaGxxVf5a5uRBM+hzx
7oLf
Key-Derivation: Argon2id
Argon2-Memory: 8192
Argon2-Passes: 21
Argon2-Parallelism: 1
Argon2-Salt: 0eb8bb9308628bae7162b5b47ddd5d5c
Private-Lines: 1
4K7jltbq0I+ywW0EJspb9jwsyZM0t5wwLKxAQmCAfjB7gqEzNf7fNMd+3RjJaRJ9
Private-MAC: d72587e78d72f38d0e2ca4a8047cf51f58d08cc4615dd7fbee71cf78da9890e7"""
        val lockedPub = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIJP1xrrRibvsnM1UGnURAhSaGxxVf5a5uRBM+hzx7oLf t"
        assertEquals(Found("ssh-ed25519", lockedPub), find(locked, "secret", "t")); passphraseErrors(locked)
    }

    @Test fun importsLockedEd25519() {
        assertEquals(Found("ssh-ed25519", "$LOCKED_PUB me@pc"), find(lockedKey, "påss word", "me@pc")); passphraseErrors(lockedKey)
        assertEquals("ssh-ed25519" to "SHA256:4N0w6pyUevg/QK2Ce7ApuzR4rKcZgjGQJN9t9ohOM+g", KeyGen.fingerprint(KeyGen.load(lockedKey, "påss word").public))
    }

    @Test fun clearErrors() {
        fun error(s: String) = assertFailsWith<SshError> { KeyGen.importKey(s) }.message!!
        assertTrue("empty" in error("  "))
        assertTrue("public key" in error(KeyGen.ed25519("x").publicKey))
        assertTrue("not a private key" in error("hello"))
        assertTrue("could not be read" in error("-----BEGIN OPENSSH PRIVATE KEY-----\nAAAA\n-----END OPENSSH PRIVATE KEY-----"))
        assertTrue("could not be read" in error("-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----"))
    }

    /** As `openssl genpkey -algorithm ed25519` writes it. Throwaway key, also with the passphrase "secret". */
    @Test fun importsOpensslEd25519() {
        val want = Found("ssh-ed25519", "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIKvMU1GCLvxWV94yw8E7al71HztkAnJaKrZYg9PBhPF/")
        assertEquals(want, find("""-----BEGIN PRIVATE KEY-----
MC4CAQAwBQYDK2VwBCIEILDpo/48slXbzEd2Fir7HcB0wDh+gyP2rG5fqtfBcHhw
-----END PRIVATE KEY-----"""))
        val locked = """-----BEGIN ENCRYPTED PRIVATE KEY-----
MIGbMFcGCSqGSIb3DQEFDTBKMCkGCSqGSIb3DQEFDDAcBAhQrvZhxWpDdQICCAAw
DAYIKoZIhvcNAgkFADAdBglghkgBZQMEASoEEPHjl9F1YyJxr/lTonj5tPIEQGnF
tSeutuOGJKkTlKo+QndUbux1FC0wrf4rDnhftC2sOMdTrSj7r8ZSs6+T4Zp/G78Z
tjujwnmM5iVen7YxS80=
-----END ENCRYPTED PRIVATE KEY-----"""
        assertEquals(want, find(locked, "secret")); passphraseErrors(locked)
    }
}
