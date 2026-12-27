package com.picad.netssh

import org.junit.Test
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class KeyInstallerTest : SshTestBase() {
    @Test fun installTwice() {
        val sv = server(); val h = saved(sv.host(), null); val k = newKey()
        KeyInstaller.install(h, "u", "pw", k).let { assertTrue("Key added" in it.message && it.verified, it.message) }
        assertEquals(k.publicKey + "\n", sv.authorized.readText())
        fun mode(f: java.io.File) = PosixFilePermissions.toString(Files.getPosixFilePermissions(f.toPath()))
        if (!AppDirs.isWindows) { assertEquals("rw-------", mode(sv.authorized)); assertEquals("rwx------", mode(sv.authorized.parentFile)) }   // Windows has no such modes
        // The same key with another comment is still the same key.
        KeyInstaller.install(h, "u", "pw", k.copy(publicKey = k.publicKey.replace("me@pc", "other"))).let { assertTrue("already" in it.message && it.verified, it.message) }
        assertEquals(1, sv.authorized.readLines().size)
    }

    @Test fun keepsOtherKeysAndIgnoresCommentedOnes() {
        val sv = server(); val k = newKey(); sv.authorized.parentFile.mkdirs()
        val before = "# ${k.publicKey}\n${KeyGen.ed25519("old").publicKey}"   // no line end
        sv.authorized.writeText(before)
        assertTrue("Key added" in KeyInstaller.install(saved(sv.host(), null), "u", "pw", k).message)
        assertEquals("$before\n${k.publicKey}\n", sv.authorized.readText())
    }

    @Test fun withTheHostsOwnKeyInsteadOfAPassword() {
        val sv = server(password = null); val old = newKey(); val new = newKey(); sv.authorize(old)
        assertTrue(KeyInstaller.install(saved(sv.host(keyId = old.id), null), "u", "", new).verified)
    }

    @Test fun withTheHostsOwnKeyEvenIfAWrongPasswordIsSaved() {
        val sv = server(); val old = newKey(); val new = newKey(); sv.authorize(old)
        assertTrue(KeyInstaller.install(saved(sv.host(keyId = old.id), "outdated"), "u", "", new).verified)
    }

    @Test fun withTheSavedPassword() { val sv = server(); assertTrue(KeyInstaller.install(saved(sv.host()), "u", "", newKey()).verified) }

    @Test fun addedButTheKeyLoginDoesNotWork() {
        val sv = server(); sv.server.setPublickeyAuthenticator { _, _, _ -> false }
        KeyInstaller.install(saved(sv.host()), "u", "pw", newKey()).let { assertTrue("Key added" in it.message && "Could not verify" in it.message && !it.verified, it.message) }
    }

    @Test fun wrongPassword() {
        val sv = server(); val h = saved(sv.host(), null)
        assertEquals("Login failed. Check the username and password.", assertFailsWith<SshError> { KeyInstaller.install(h, "u", "bad", newKey()) }.message)
        assertEquals("Enter the server password.", assertFailsWith<SshError> { KeyInstaller.install(h, "u", "", newKey()) }.message)
    }

    @Test fun onlyRealKeysReachTheShell() {
        val good = KeyGen.ed25519("x").publicKey; val (type, blob) = good.split(" ")
        for (bad in listOf("", "hello", "ssh-ed25519", "$type AAAA", "$type ${blob}\$(id)", "$type ${blob.dropLast(1)}'", "$type $blob\nssh-rsa x", "ssh-rsa $blob", "$type;id $blob", "$type \"$blob\"", "$type `$blob`", "command=\"x\" $good"))
            assertFailsWith<SshError>(bad) { KeyInstaller.checked(bad) }
        val (key, comment) = KeyInstaller.checked("$type $blob a'b\"c\$(id)`x`\\;é|&")
        assertEquals("$type $blob", key); assertTrue(Regex("[A-Za-z0-9@._ -]*").matches(comment), comment)
        assertEquals(2, KeyInstaller.command(key, comment).count { it == '\'' })
    }
}
