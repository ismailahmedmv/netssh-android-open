package com.picad.netssh

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VaultAdapterTest {
    @get:Rule val tmp = TemporaryFolder()
    private val a = DesktopVaultAdapter
    @Before fun start() { fresh() }
    private fun fresh() { val d = tmp.newFolder(); Vault.onChange = null; Secrets.onChange = null; Secrets.init(d, protectorFor(d)); Vault.init(d) }
    private fun rec(key: String, json: String) = key.split("/", limit = 2).let { (k, id) -> Rec(k, id, 1, "x", false, Json.parseToJsonElement(json).jsonObject) }
    private fun gone(key: String) = key.split("/", limit = 2).let { (k, id) -> Rec(k, id, 1, "x", true) }
    private fun recs() = a.snapshot().first.map { (k, d) -> k.split("/", limit = 2).let { (kind, id) -> Rec(kind, id, 1, "x", false, d) } }
    private fun canonAll() = canon(JsonObject(a.snapshot().first))

    @Test fun roundTripOnAnotherDevice() {
        val key = SshKey(label = "K", type = "ssh-ed25519", publicKey = "ssh-ed25519 AAAA"); val jump = Host(label = "Jump", hostname = "j", port = 2200, username = "u")
        val sn = Snippet(name = "df", script = "df -h\n"); val host = Host(label = "Web", hostname = "w", username = "root", keyId = key.id, jumpHostId = jump.id, group = "Servers", startupSnippetId = sn.id)
        val fwd = PortForward(label = "db", hostId = host.id, localPort = 5433, remoteHost = "10.0.0.2", remotePort = 5432, enabled = false)
        val s = Snapshot(listOf(jump, host), listOf(key), listOf(sn), listOf(KnownHost("Web.Example:22", "ssh-ed25519", "SHA256:x", 5)), listOf(fwd), Settings(theme = "Dracula", fontSize = 15))
        Secrets.setAll(mapOf(key.secretAccount to "PEM", key.passphraseAccount to "pp", host.passwordAccount to "pw")); Vault.update { s }
        val before = canonAll(); val all = recs()
        assertEquals(SyncCrypto.groupId("Servers"), a.snapshot().first["host/${host.id}"]!!["groupId"]!!.jsonPrimitive.content)
        assertTrue("known/web.example:22" in a.snapshot().first)
        fresh(); a.apply(all)
        assertEquals("nothing may look edited after a sync", before, canonAll())
        assertEquals(s.hosts.toSet(), Vault.s.hosts.toSet()); assertEquals(s.keys, Vault.s.keys); assertEquals(s.forwards, Vault.s.forwards); assertEquals(s.settings, Vault.s.settings)
        assertEquals("PEM", Secrets.get(key.secretAccount)); assertEquals("pp", Secrets.get(key.passphraseAccount)); assertEquals("pw", Secrets.get(host.passwordAccount))
        a.apply(all.map { gone(it.key) })
        assertEquals(setOf("settings/app"), a.snapshot().second); assertFalse(Secrets.has(key.secretAccount) || Secrets.has(host.passwordAccount))
    }

    @Test fun recordsFromOtherPlatforms() {
        val h = rec("host/h1", """{"label":"iOS","hostname":"h","port":22.0,"username":"u","groupId":"G1","tags":["a"],"identityId":"i1","keyId":null,"jumpHostId":"","useMosh":true,"env":{"A":"b"},"password":null}""")
        val dyn = rec("forward/f1", """{"label":"socks","kind":"dynamic","hostId":"h1","localPort":1080}"""); val identity = rec("identity/i1", """{"label":"Admin","username":"root","keyId":"K1","password":"shared"}""")
        val part = rec("forward/f2", """{"label":null,"hostId":null,"localPort":8080,"destination":"d","destinationPort":80,"enabled":true}""")
        assertTrue(a.understands(h) && a.understands(part) && a.understands(gone("forward/f1"))); assertTrue(a.understands(identity)); assertFalse(a.understands(dyn) || a.understands(rec("future/1", "{}")))
        Vault.update { it.copy(hosts = listOf(Host(id = "h1", lastConnected = 7)), forwards = listOf(PortForward("f1", "local", "h1", 1, "d", 2))) }
        a.apply(listOf(h, dyn, part, identity, rec("group/g1", """{"name":"Lab"}""")))
        assertEquals(Host("h1", "iOS", "h", 22, "u", group = "Lab", lastConnected = 7, identityId = "i1"), Vault.s.hosts.single())
        assertEquals("a forward we can't show replaces the local one", listOf("f2"), Vault.s.forwards.map { it.id })
        assertEquals(Identity("i1", "Admin", "root", "k1"), Vault.identity("i1")); assertEquals("shared", Secrets.get("id-pw-i1"))
        val back = a.snapshot().first
        assertEquals("i1", back["host/h1"]!!["identityId"]!!.jsonPrimitive.content); assertEquals("shared", back["identity/i1"]!!["password"]!!.jsonPrimitive.content)
        assertEquals("g1", back["host/h1"]!!["groupId"]!!.jsonPrimitive.content); assertEquals(JsonNull, back["forward/f2"]!!["hostId"]); assertEquals(JsonNull, back["host/h1"]!!["jumpHostId"])
        a.apply(listOf(gone("identity/i1"))); assertNull(Vault.identity("i1")); assertFalse(Secrets.has("id-pw-i1"))
    }

    /** What an older app on another device doesn't send must not get lost here. */
    @Test fun desktopSettingsAreKept() {
        fun fields() = a.snapshot().first["host/h1"]!!.filterKeys { it.startsWith("desktop") }.mapValues { it.value.toString() }
        a.apply(listOf(rec("host/h1", """{"hostname":"h"}"""))); assertEquals("nothing is sent that was never set", emptyMap<String, String>(), fields())
        a.apply(listOf(rec("host/h1", """{"hostname":"h","desktopPort":5902,"desktopViewOnly":false,"desktopQuality":"High"}""")))
        val all = mapOf("desktopPort" to "5902", "desktopViewOnly" to "false", "desktopQuality" to "\"High\""); assertEquals(all, fields())
        a.apply(listOf(rec("host/h1", """{"hostname":"new"}"""))); assertEquals("a device that doesn't know them changes nothing", all, fields())
    }

    @Test fun groupRenamesAndDeletes() {
        Vault.update { it.copy(hosts = listOf(Host("a", group = "Servers"), Host("b", group = "Lab"), Host("c", group = "Old"))) }
        val s = SyncCrypto.groupId("Servers"); val l = SyncCrypto.groupId("Lab"); val o = SyncCrypto.groupId("Old")
        // Groups made here, then swapped, renamed or deleted on another device.
        a.apply(listOf(rec("group/$s", """{"name":"Lab"}"""), rec("group/$l", """{"name":"Servers"}"""), gone("group/$o")))
        assertEquals(listOf("Lab", "Servers", ""), Vault.s.hosts.map { it.group })
        val out = a.snapshot().first; assertEquals(s, out["host/a"]!!["groupId"]!!.jsonPrimitive.content); assertEquals("Lab", out["group/$s"]!!["name"]!!.jsonPrimitive.content)
        // The old name used again must not take the id of the renamed group.
        a.apply(listOf(rec("group/$l", """{"name":"Prod"}"""))); Vault.update { it.copy(hosts = it.hosts + Host("d", group = "Servers") + Host("e", group = "Lab2")) }
        val g = a.snapshot().first; assertEquals("Prod", g["group/$l"]!!["name"]!!.jsonPrimitive.content)
        assertEquals(SyncCrypto.groupId("Servers"), g["host/a"]!!["groupId"]!!.jsonPrimitive.content)
        assertNotEquals(g["host/a"]!!["groupId"], g["host/d"]!!["groupId"])
    }

    @Test fun twoGroupsWithOneNameBothStay() {
        a.apply(listOf(rec("group/g2", """{"name":"Prod"}"""), rec("group/g1", """{"name":"Prod"}"""), rec("group/g0", """{"name":""}"""), rec("host/h", """{"groupId":"g2"}""")))
        val (out, present) = a.snapshot()
        assertTrue(present.containsAll(setOf("group/g0", "group/g1", "group/g2"))); assertEquals("g1", out["host/h"]!!["groupId"]!!.jsonPrimitive.content)
        a.apply(listOf(gone("group/g2"))); assertEquals("Prod", Vault.s.hosts.single().group)
        a.apply(listOf(gone("group/g1"))); assertEquals("", Vault.s.hosts.single().group); assertEquals(JsonNull, a.snapshot().first["host/h"]!!["groupId"])
    }

    @Test fun keyWithoutItsPrivateKeyIsPresentButNotSent() {
        Vault.update { it.copy(keys = listOf(SshKey("k", "K", "t", "p"))) }
        val (out, present) = a.snapshot(); assertFalse("key/k" in out); assertTrue("key/k" in present)
    }

    @Test fun unreadableSecretsAreLeftOutAndRestored() {
        Vault.update { it.copy(hosts = listOf(Host("h"), Host("n")), keys = listOf(SshKey("k", "K", "t", "p"))) }
        Secrets.setAll(mapOf("host-pw-h" to "pw", "key-k" to "PEM", "key-pp-k" to "pp")); val ledger = recs(); val dir = tmp.newFolder()
        Secrets.init(dir, object : Protector { override fun protect(plain: ByteArray) = byteArrayOf(1); override fun unprotect(sealed: ByteArray) = error("no") })
        Secrets.setAll(mapOf("host-pw-h" to "?", "key-k" to "?", "key-pp-k" to "?"))
        val p = protectorFor(dir); Secrets.init(dir, p)
        val (out, present) = a.snapshot()
        assertFalse("password" in out["host/h"]!!); assertEquals(JsonNull, out["host/n"]!!["password"]); assertFalse("key/k" in out); assertTrue("key/k" in present)
        a.restore(ledger, vaultLost = false, secretsLost = false)
        assertEquals(listOf("pw", "PEM", "pp"), listOf("host-pw-h", "key-k", "key-pp-k").map(Secrets::get))
    }
}
