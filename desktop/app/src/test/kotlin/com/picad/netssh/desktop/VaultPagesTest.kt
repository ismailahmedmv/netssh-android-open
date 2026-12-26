@file:OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
package com.picad.netssh.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.NativeClipboard
import androidx.compose.ui.test.*
import com.picad.netssh.*
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.io.File
import kotlin.test.*

/** The keychain, snippets, port forwarding, known hosts and settings pages. */
class VaultPagesTest : PageTest() {
    /** A throwaway Ed25519 key, the one of the core tests. */
    private val locked = """-----BEGIN OPENSSH PRIVATE KEY-----
b3BlbnNzaC1rZXktdjEAAAAACmFlczI1Ni1jdHIAAAAGYmNyeXB0AAAAGAAAABBw
HGtod14digUuwOGpBDF7AAAAEAAAAAEAAAAzAAAAC3NzaC1lZDI1NTE5AAAAIIyQ
SE0ten87ClW2aAy14FSW0Bvuqg8ZmBARhTCUrvJ2AAAAkBW5RcrQQmiIOYNQqaz0
a+fGjnhg9UgPdj05nCOR9m/FpNvN6A82o9pV4Jkqi8O+rr87NsuEhPfr5WQWZwbP
tBlLgxVlsRr2XsEGz6wiVseANDZtNuvPcExSTfdRXZ7Bw0sweMpRrb3EJnQ06I3S
BsRbmbak+9atoSBKPJGI01j37lWtnVeZ2/fevzKlmBrHaA==
-----END OPENSSH PRIVATE KEY-----"""
    private val lockedPublic = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIIyQSE0ten87ClW2aAy14FSW0Bvuqg8ZmBARhTCUrvJ2"

    private fun ComposeUiTest.field(label: String) = onNode(hasContentDescription(label) and hasSetTextAction())
    /** The last one is the one on top, in a dialog. */
    private fun ComposeUiTest.press(text: String) { onAllNodes((hasText(text) or hasContentDescription(text)) and hasClickAction()).onLast().performClick(); waitForIdle() }
    private fun ComposeUiTest.sees(text: String) = onAllNodes(hasText(text, true)).fetchSemanticsNodes().isNotEmpty()
    private fun ComposeUiTest.check(text: String) = assertTrue(sees(text), "not on the screen: $text")
    private fun ComposeUiTest.wait(text: String) = waitUntil(text, 10_000) { sees(text) }


    private fun key(label: String) = KeyGen.ed25519(label).let { g -> SshKey(label = label, type = "ED25519", publicKey = g.publicKey).also { k -> Secrets.set(k.secretAccount, g.privatePem); Vault.update { it.copy(keys = it.keys + k) } } }
    private fun hosts(vararg h: Host) = Vault.update { it.copy(hosts = h.toList()) }

    // ---- Keychain

    @Test fun makesAKey() = page({ KeysPage(app) }) {
        shot("keys-empty"); press("New Key"); shot("keys-new")
        field("Label").assertIsFocused().performTextInput("a"); field("Label").assertTextEquals("a")   // typing replaces the suggestion
        field("Label").performTextReplacement("  "); press("Make key"); check("Enter a label."); assertTrue(Vault.s.keys.isEmpty())
        field("Label").performTextReplacement(" laptop "); field("Label").performKeyInput { pressKey(Key.Enter) }
        wait("Public key"); val k = Vault.s.keys.single(); shot("keys-dialog")
        assertEquals("laptop" to "ED25519", k.label to k.type)
        assertEquals(k.publicKey, KeyGen.importKey(Secrets.get(k.secretAccount)!!, null, "laptop").publicKey)
        check(k.publicKey); assertFalse(sees("PRIVATE KEY"))
        press("Done"); assertFalse(sees("Public key")); check("laptop")
    }

    @Test fun importsAKey() = page({ KeysPage(app) }) {
        press("Import Key"); press("Import"); wait("The key is empty.")
        field("Private key").performTextInput(lockedPublic); press("Import"); wait("This is a public key.")
        field("Private key").performTextReplacement("\uFEFF" + locked.replace("\n", "\r\n") + "\r\n\r\n"); press("Import"); wait("Enter its passphrase."); shot("keys-import-passphrase")
        field("Passphrase").assertIsFocused().performTextInput("nope"); press("Import"); wait("Wrong passphrase"); assertTrue(Vault.s.keys.isEmpty())
        field("Label").performTextInput("Old laptop"); field("Passphrase").performTextReplacement("påss word"); field("Passphrase").performKeyInput { pressKey(Key.Enter) }
        waitUntil("saved", 10_000) { Vault.s.keys.isNotEmpty() }; waitForIdle(); assertFalse(sees("Passphrase"))
        val k = Vault.s.keys.single()
        assertEquals(listOf("Old laptop", "ED25519", "$lockedPublic Old laptop"), listOf(k.label, k.type, k.publicKey))
        assertEquals("$locked\n" to "påss word", Secrets.get(k.secretAccount) to Secrets.get(k.passphraseAccount))

        // The same key again.
        press("Import Key"); field("Private key").performTextInput(locked); field("Passphrase").performTextInput("påss word"); press("Import")
        wait("This key is already in your keychain, as Old laptop."); shot("keys-import-twice"); assertEquals(1, Vault.s.keys.size)
    }

    /** The iPhone reads only OpenSSH keys, so others are saved in that format, and then without a passphrase. */
    @Test fun importConvertsOtherFormats() = page({ KeysPage(app) }) {
        val pem = "-----BEGIN PRIVATE KEY-----\n${java.util.Base64.getEncoder().encodeToString(java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().private.encoded)}\n-----END PRIVATE KEY-----"
        press("Import Key"); field("Private key").performTextInput(pem); field("Passphrase").performTextInput("not needed"); press("Import"); waitUntil("saved", 10_000) { Vault.s.keys.isNotEmpty() }; waitForIdle()
        val k = Vault.s.keys.single(); val saved = Secrets.get(k.secretAccount)!!; assertTrue(saved.startsWith("-----BEGIN OPENSSH PRIVATE KEY-----")); assertFalse(Secrets.has(k.passphraseAccount))
        assertEquals(k.publicKey, KeyGen.importKey(saved, null, k.label).publicKey)
    }

    @Test fun importCompletesAKeyWithoutItsPrivatePart() {
        val k = key("phone"); val pem = Secrets.get(k.secretAccount)!!; Secrets.set(k.secretAccount, null)
        page({ KeysPage(app) }) {
            check("Private key is missing on this PC"); shot("keys-missing"); press("phone"); check("Import it here"); press("Done")
            press("Import Key"); field("Private key").performTextInput(pem); press("Import"); waitUntil("saved", 10_000) { Secrets.get(k.secretAccount) == pem }; waitForIdle()
            assertEquals(listOf(k), Vault.s.keys); assertFalse(sees("Private key is missing"))
        }
    }

    @Test fun unreadablePrivateKeySaysWhy() {
        val k = key("laptop"); val pem = Secrets.get(k.secretAccount)!!
        // As after an administrator's reset of the Windows password.
        Secrets.init(dir, object : Protector { override fun protect(plain: ByteArray) = plain; override fun unprotect(sealed: ByteArray): ByteArray = if (String(sealed) == pem) sealed else error("no") })
        page({ KeysPage(app) }) {
            check("This Windows account can't read the private key"); assertFalse(sees("Private key is missing")); shot("keys-unreadable")
            press("Import Key"); field("Private key").performTextInput(pem); press("Import"); waitUntil("saved", 10_000) { Secrets.get(k.secretAccount) == pem }; waitForIdle(); assertFalse(sees("can't read the private key"))
        }
    }

    @Test fun importsFromAFile() {
        val big = File(dir, "big").apply { writeBytes(ByteArray(64 * 1024 + 1) { 'a'.code.toByte() }) }; val good = File(dir, "id_ed25519").apply { writeText(KeyGen.ed25519("x").privatePem) }
        var next = big
        page({ KeysPage(app) { it(next) } }) {
            press("Import Key"); press("Choose file..."); wait("This file is too big to be a private key.")
            next = File(dir, "gone"); press("Choose file..."); wait("The file could not be opened.")
            next = good; press("Choose file..."); wait("BEGIN OPENSSH"); field("Label").assertTextEquals("id_ed25519"); shot("keys-import")
            field("Label").performTextReplacement("Mine"); press("Choose file..."); waitForIdle(); press("Import")
            waitUntil("saved", 10_000) { Vault.s.keys.isNotEmpty() }; assertEquals("Mine", Vault.s.keys.single().label)
        }
    }

    @Test fun renamesCopiesAndInstalls() {
        val k = key("laptop"); val copied = mutableListOf<String>(); var broken = false
        val clipboard = object : Clipboard {
            @Suppress("OVERRIDE_DEPRECATION") override val nativeClipboard: NativeClipboard get() = error("not used")
            override suspend fun getClipEntry(): ClipEntry? = null
            override suspend fun setClipEntry(clipEntry: ClipEntry?) { check(!broken) { "cannot open system clipboard" }; copied += (clipEntry!!.nativeClipEntry as StringSelection).getTransferData(DataFlavor.stringFlavor) as String }
        }
        page({ CompositionLocalProvider(LocalClipboard provides clipboard) { KeysPage(app) } }) {
            press("laptop"); press("Copy public key"); check("Copied"); assertEquals(listOf(k.publicKey), copied)
            broken = true; press("Copied"); assertEquals("The clipboard is in use by another program. Try again.", app.problem)
            field("Label").performTextReplacement(""); press("Done"); check("Enter a label.")
            field("Label").performTextReplacement("Work laptop "); press("Add to a server")
            assertEquals(null to k.copy(label = "Work laptop"), app.installing); assertEquals("Work laptop", Vault.s.keys.single().label); assertFalse(sees("Public key"))
        }
    }

    @Test fun deletesAKeyAndTakesItFromItsHosts() {
        val k = key("laptop"); val other = key("work"); Secrets.set(k.passphraseAccount, "p")
        hosts(Host(label = "Cloud PC", hostname = "a", keyId = k.id), Host(label = "Web Server", hostname = "b", keyId = k.id), Host(label = "Pi", hostname = "c", keyId = other.id))
        page({ KeysPage(app) }) {
            shot("keys"); press("laptop"); press("Delete"); check("Cloud PC and Web Server use this key"); shot("keys-delete")
            press("Cancel"); assertEquals(2, Vault.s.keys.size); check("Public key")
            press("Delete"); press("Delete"); assertFalse(sees("Public key"))
            assertEquals(listOf(other), Vault.s.keys); assertEquals(listOf(null, null, other.id), Vault.s.hosts.map { it.keyId }); assertEquals(listOf(k.id), Vault.s.deleted)
            assertFalse(Secrets.has(k.secretAccount) || Secrets.has(k.passphraseAccount)); assertTrue(Secrets.has(other.secretAccount))
        }
    }

    // ---- Snippets

    @Test fun snippets() = page({ SnippetsPage(app) }) {
        shot("snippets-empty"); press("New Snippet"); press("Save"); check("Enter a name."); check("Enter a command."); shot("snippets-invalid")
        field("Name").performTextInput(" Restart service "); field("Command").performTextInput("cd /srv\nsudo systemctl restart {{SERVICE}}\n")
        field("Command").performKeyInput { pressKey(Key.Tab) }; field("Command").assertIsNotFocused(); shot("snippets-editor"); press("Save")
        val s = Vault.s.snippets.single(); assertEquals("Restart service" to "cd /srv\nsudo systemctl restart {{SERVICE}}", s.name to s.script); check("cd /srv")
        hosts(Host(label = "Cloud PC", hostname = "a", startupSnippetId = s.id), Host(label = "Pi", hostname = "b", startupSnippetId = "other"))
        press("Restart service"); field("Name").performTextReplacement("Restart"); field("Name").performKeyInput { pressKey(Key.Enter) }; waitForIdle()
        assertEquals(s.copy(name = "Restart"), Vault.s.snippets.single()); shot("snippets")
        press("Delete Restart"); check("Cloud PC"); press("Cancel"); assertEquals(1, Vault.s.snippets.size)
        press("Delete Restart"); press("Delete")
        assertTrue(Vault.s.snippets.isEmpty()); assertEquals(listOf(null, "other"), Vault.s.hosts.map { it.startupSnippetId }); assertEquals(listOf(s.id), Vault.s.deleted)
    }

    // ---- Port forwarding

    @Test fun forwardNeedsAHost() = page({ ForwardsPage(app) }) { check("Add a host first"); shot("forwards-no-host"); press("New Rule"); check("Add the host on the Hosts page"); press("OK"); assertFalse(sees("Destination host")) }

    @Test fun forwards() {
        val cloud = Host(label = "Cloud PC", hostname = "a"); val web = Host(hostname = "web.example.com"); hosts(cloud, web)
        page({ ForwardsPage(app) }) {
            press("New Rule"); field("Local port").performTextReplacement("0"); field("Destination host").performTextReplacement(" "); field("Destination port").performTextReplacement("65536"); press("Save")
            assertEquals(2, onAllNodes(hasText("Enter a port from 1 to 65535.")).fetchSemanticsNodes().size); check("Enter a host name or an IP address."); shot("forwards-invalid"); assertTrue(Vault.s.forwards.isEmpty())
            field("Label").performTextInput("Web admin"); field("Local port").performTextReplacement(" 80 "); field("Destination host").performTextReplacement(" 127.0.0.1 "); field("Destination port").performTextReplacement("8080"); press("Save")
            val f = Vault.s.forwards.single(); assertEquals(PortForward(f.id, "Web admin", cloud.id, 80, "127.0.0.1", 8080), f); check("localhost:80 → 127.0.0.1:8080 via Cloud PC")

            // A second rule for the same port is allowed, with a warning.
            press("New Rule"); press("Host: Cloud PC"); press("web.example.com"); assertFalse(sees("Web admin uses port")); field("Local port").performTextReplacement("80"); check("Web admin uses port 80 too"); shot("forwards-editor"); press("Save")
            assertEquals(listOf(cloud.id, web.id), Vault.s.forwards.map { it.hostId }); check("Port 80")
            onNodeWithContentDescription("Web admin is on").assertIsOn().performClick(); waitForIdle(); assertEquals(listOf(false, true), Vault.s.forwards.map { it.enabled }); shot("forwards")

            // Editing keeps the switch as it is.
            press("Web admin"); field("Label").performTextReplacement("Admin"); press("Save"); assertEquals(f.copy(label = "Admin", enabled = false), Vault.s.forwards.first())
            onNodeWithText("Port 80").performMouseInput { rightClick() }; press("Delete"); check("Delete Port 80?"); press("Cancel")
            press("Delete Admin"); press("Cancel"); assertEquals(2, Vault.s.forwards.size); press("Delete Admin"); press("Delete")
            assertEquals(listOf(web.id), Vault.s.forwards.map { it.hostId }); assertEquals(listOf(f.id), Vault.s.deleted)
        }
    }

    // ---- Known hosts

    @Test fun knownHosts() = page({ KnownHostsPage(app) }) {
        check("Hosts you trust are listed here."); val print = "SHA256:" + "x".repeat(43)
        Vault.update { it.copy(knownHosts = listOf(KnownHost("Web.example.com:22", "ssh-ed25519", print), KnownHost("web.example.com:22", "ssh-rsa", print), KnownHost("pi.local:22", "ssh-ed25519", print))) }; waitForIdle()
        check("ssh-ed25519 $print"); shot("known"); onAllNodes(hasText("Remove") and hasClickAction()).onFirst().performClick(); check("asks you about its key again"); shot("known-remove")
        press("Cancel"); assertEquals(3, Vault.s.knownHosts.size)
        onAllNodes(hasText("Remove") and hasClickAction()).onFirst().performClick(); press("Remove"); assertEquals(listOf("pi.local:22"), Vault.s.knownHosts.map { it.host })
    }

    // ---- Settings

    @Test fun settings() {
        val phone = Settings(theme = "Dracula", fontSize = 24, keepScreenOn = false, uiStyle = "Liquid Glass", appearance = "Dark"); Vault.update { it.copy(settings = phone) }
        val opened = mutableListOf<String>()
        page({ SettingsPage(app) { opened += it } }) {
            check("Development build"); check("20"); shot("settings"); assertEquals(phone, Vault.s.settings)
            onNodeWithContentDescription("Larger font").assertIsNotEnabled(); press("Smaller font"); assertEquals(phone.copy(fontSize = 19), Vault.s.settings)
            press("Classic"); onNode(hasText("Classic")).assertIsSelected(); press("Backspace sends Ctrl+H")
            assertEquals(phone.copy(fontSize = 19, theme = "Classic", backspaceCtrlH = true), Vault.s.settings); shot("settings-changed")
            press("Privacy policy"); press("Support"); assertEquals(listOf("privacy", "support").map { "https://ismailahmedmv.github.io/netssh/$it.html" }, opened)
        }
    }

    /** Nothing is lost or closed when the disk is full. */
    @Test fun failedSaveKeepsTheDialog() = page({ SnippetsPage(app) }) {
        press("New Snippet"); field("Name").performTextInput("Disk"); field("Command").performTextInput("df -h"); dir.deleteRecursively(); press("Save")
        assertTrue("Couldn't save" in app.problem!!); field("Command").assertTextContains("df -h")
    }

    @Test fun longLists() {
        Vault.update { v -> v.copy(snippets = (1..40).map { Snippet(name = "Snippet $it", script = "echo $it ".repeat(30)) }) }
        page({ SnippetsPage(app) }) { onNode(hasScrollToIndexAction()).performScrollToIndex(39); check("Snippet 40"); shot("snippets-long"); press("Edit"); check("Edit snippet"); shot("snippets-long-edit") }
    }

    @Test fun names() = assertEquals(listOf("", "A", "A and B", "A, B and C"), listOf(listOf(), listOf("A"), listOf("A", "B"), listOf("A", "B", "C")).map(::inWords))
}
