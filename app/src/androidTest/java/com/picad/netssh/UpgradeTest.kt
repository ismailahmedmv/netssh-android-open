package com.picad.netssh

import androidx.compose.ui.test.*
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** What version 1.0 saved must still be there. The text below is what 1.0 wrote, field by field. Secrets are saved the same way since 1.0. */
class UpgradeTest : Base() {
    @Test fun from10() {
        ins.runOnMainSync {
            Secrets.set("host-pw-h1", "old password"); Secrets.set("key-k1", "old key"); Secrets.set("key-pp-k1", "old passphrase")
            File(app.filesDir, "vault.json").writeText(V10); Vault.init(app)
        }
        open(); val v = Vault.s
        assertEquals(Host("h1", "Old host", "old.example.com", 2222, "me", "k1", "h2", "Group", "s1", 1764600000000), v.hosts[0]); assertEquals(2, v.hosts.size)
        assertEquals(SshKey("k1", "Old key", "ED25519", "ssh-ed25519 AAAA old"), v.keys.single()); assertEquals("df -h", v.snippets.single().script)
        assertEquals(KnownHost("old.example.com:2222", "ssh-ed25519", "SHA256:abc", 1764600000001), v.knownHosts.single()); assertEquals(PortForward("f1", "db", "h1", 5432, "127.0.0.1", 5432, true), v.forwards.single())
        assertEquals(Settings(theme = "Dracula", fontSize = 17, keepScreenOn = false, backspaceCtrlH = true), v.settings)
        assertEquals("old password", Secrets.get(v.hosts[0].passwordAccount)); assertEquals("old key", Secrets.get(v.keys[0].secretAccount)); assertEquals("old passphrase", Secrets.get(v.keys[0].passphraseAccount))
        rule.onNodeWithText("Group").assertExists(); picture("upgrade from 1.0")
        ins.runOnMainSync { Vault.upsertHost(v.hosts[1].copy(label = "Changed")); Vault.init(app) }
        assertEquals(v.copy(hosts = listOf(v.hosts[0], v.hosts[1].copy(label = "Changed"))), Vault.s)
    }
    private companion object { const val V10 = """{"hosts":[{"id":"h1","label":"Old host","hostname":"old.example.com","port":2222,"username":"me","keyId":"k1","jumpHostId":"h2","group":"Group","startupSnippetId":"s1","lastConnected":1764600000000},{"id":"h2","label":"","hostname":"192.0.2.9","port":22,"username":"root","keyId":null,"jumpHostId":null,"group":"","startupSnippetId":null,"lastConnected":null}],"keys":[{"id":"k1","label":"Old key","type":"ED25519","publicKey":"ssh-ed25519 AAAA old"}],"snippets":[{"id":"s1","name":"Disk","script":"df -h"}],"knownHosts":[{"host":"old.example.com:2222","type":"ssh-ed25519","fingerprint":"SHA256:abc","added":1764600000001}],"forwards":[{"id":"f1","label":"db","hostId":"h1","localPort":5432,"remoteHost":"127.0.0.1","remotePort":5432,"enabled":true}],"settings":{"theme":"Dracula","fontSize":17,"biometricLock":false,"keepScreenOn":false,"backspaceCtrlH":true,"uiStyle":"iOS 27","appearance":"System"},"deleted":["x1"]}""" }
}
