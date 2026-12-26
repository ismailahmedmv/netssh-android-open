package com.picad.netssh

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Whole sync runs against a fake Google. Vault, Secrets and SyncCenter are one per app, so the devices take turns. */
class SyncCenterTest {
    @get:Rule val tmp = TemporaryFolder()
    private val c = SyncCenter
    private lateinit var g: FakeGoogle
    private lateinit var a: File; private lateinit var b: File
    private val pw = "correct horse"

    @Before fun start() { g = FakeGoogle(); GoogleDrive.config = g.config; a = tmp.newFolder("PC-A"); b = tmp.newFolder("PC-B"); c.tickMs = 300_000; c.editDelayMs = 20 }
    @After fun stop() { c.close(); GoogleDrive.config = null; g.close(); c.editDelayMs = 3_000 }

    private fun wait(what: String, ok: () -> Boolean) { val end = System.nanoTime() + 10_000_000_000; while (!ok()) { if (System.nanoTime() > end) fail("$what (status: ${c.status.value})"); Thread.sleep(3) } }
    private fun idle() = wait("still busy") { !c.busy.value }
    private fun on(dir: File) { c.close(); Secrets.init(dir, protectorFor(dir)); Vault.init(dir); c.init(dir, dir.name) }
    private fun connect(dir: File, auto: Boolean = false) {
        on(dir); c.setAuto(auto); c.setProvider("gdrive"); c.connect { GoogleDrive.connect(g::allow) }
        wait("connect") { c.googleConnected.value && !c.connecting.value && c.need.value != SyncCenter.Need.NONE }; idle()
    }
    private fun enter(p: String) { c.submitPassword(p); idle() }
    private fun sync() { c.syncNow(); idle(); assertTrue(c.status.value, c.status.value.startsWith("Up to date")) }
    /** Both devices connected; A has a host with a password and a key. */
    private fun pair() {
        connect(a); assertEquals(SyncCenter.Need.CREATE, c.need.value)
        Vault.upsertHost(Host("h1", "Web", "w", group = "Servers", keyId = "k1")); Vault.update { it.copy(keys = listOf(SshKey("k1", "K", "t", "pub"))) }
        Secrets.setAll(mapOf("host-pw-h1" to "pw", "key-k1" to "PEM-secret", "key-pp-k1" to "pp")); enter(pw)
        assertEquals(SyncCenter.Need.NONE, c.need.value); assertTrue(c.status.value.startsWith("Up to date"))
        connect(b); assertEquals(SyncCenter.Need.ENTER, c.need.value); enter(pw)
    }

    @Test fun twoDevices() {
        pair()
        assertEquals("Servers", Vault.s.hosts.single().group); assertEquals(listOf("pw", "PEM-secret", "pp"), listOf("host-pw-h1", "key-k1", "key-pp-k1").map(Secrets::get))
        assertEquals(listOf("PC-B" to true, "PC-A" to false), c.devices.value.map { it.name to it.thisDevice }); assertEquals("windows", c.devices.value[1].platform)
        assertTrue(g.files.values.none { "PEM-secret" in it.text || "\"label\"" in it.text })
        Vault.upsertHost(Vault.host("h1")!!.copy(label = "Web 2")); Secrets.set("host-pw-h1", "pw2"); Vault.update { it.copy(snippets = listOf(Snippet("s1", "df", "df -h"))) }; sync()
        on(a); assertTrue(c.ready); assertNotNull(c.lastSync.value); sync()
        assertEquals("Web 2", Vault.s.hosts.single().label); assertEquals("pw2", Secrets.get("host-pw-h1")); assertEquals("df", Vault.s.snippets.single().name)
        Vault.deleteHost("h1"); sync(); on(b); sync(); assertTrue(Vault.s.hosts.isEmpty()); assertFalse(Secrets.has("host-pw-h1"))
        val writes = g.calls.count { it.startsWith("PATCH") }; sync(); assertEquals("nothing to write", writes, g.calls.count { it.startsWith("PATCH") })
    }

    @Test fun wrongPasswordAndForget() {
        connect(a); enter(pw); connect(b); enter("wrong password")
        assertEquals("That's not the sync password for this vault.", c.status.value); assertTrue(c.problem.value); assertEquals(SyncCenter.Need.ENTER, c.need.value)
        enter(pw); assertEquals(SyncCenter.Need.NONE, c.need.value); assertFalse(c.problem.value)
        c.forgetKey(); assertEquals(SyncCenter.Need.ENTER, c.need.value); c.syncNow(); idle(); assertEquals(SyncCenter.Need.ENTER, c.need.value)
    }

    @Test fun callsAfterCloseDoNothing() {
        connect(a); enter(pw); c.close()
        c.syncNow(); assertFalse(c.busy.value); c.submitPassword(pw); assertFalse(c.busy.value)
    }

    @Test fun revokedAccess() {
        connect(a); enter(pw); g.revoked = true; g.access = "none"; c.syncNow(); idle()
        assertFalse(c.googleConnected.value || c.ready); assertTrue(c.status.value.contains("connect again"))
        g.revoked = false; c.connect { GoogleDrive.connect(g::allow) }; wait("sync after connecting again") { c.status.value.startsWith("Up to date") }
        c.disconnect(); assertFalse(c.ready); assertTrue(c.status.value.contains("disconnected"))
    }

    @Test fun editsSyncByThemselvesOnceAndRemoteChangesDont() {
        connect(a, auto = true); enter(pw); val lists = { g.calls.count { it.startsWith("GET /files") } }
        Vault.upsertHost(Host("h1", "Web")); wait("automatic sync") { g.calls.any { it.startsWith("PATCH") } }; idle()
        Secrets.set("host-pw-h1", "only the password changed"); wait("second") { g.calls.count { it.startsWith("PATCH") } == 2 }; idle()
        c.editDelayMs = 200; connect(b, auto = true); enter(pw); assertEquals("only the password changed", Secrets.get("host-pw-h1"))
        val n = lists(); Thread.sleep(300); assertEquals("applying remote changes started a sync", n, lists())
        c.editDelayMs = 20; c.setAuto(false); Vault.upsertHost(Host("h2")); Thread.sleep(80); assertEquals("automatic sync is off", n, lists())
    }

    @Test fun periodicSync() {
        connect(a, auto = true); enter(pw); c.close(); c.tickMs = 30; on(a); val n = g.calls.size
        wait("two rounds") { g.calls.size > n + 6 }
    }

    @Test fun notConfiguredDoesNothing() {
        connect(a); enter(pw); GoogleDrive.config = null; val n = g.calls.size
        on(a); c.connect(); c.syncNow(); Vault.upsertHost(Host("h")); Thread.sleep(50)
        assertEquals(n, g.calls.size); assertFalse(c.ready || c.connecting.value || c.busy.value); assertTrue(c.status.value.contains("isn't available"))
    }

    @Test fun losingVaultJsonDeletesNothingElsewhere() {
        pair(); Vault.update { it.copy(settings = it.settings.copy(theme = "Dracula")) }; sync(); c.close()
        File(b, "vault.json").writeText("{broken"); on(b); assertTrue(Vault.s.hosts.isEmpty())
        Vault.upsertHost(Host("new")); c.syncNow(); idle(); assertTrue(c.status.value, "put back on this device" in c.status.value)
        assertEquals(setOf("h1", "new"), Vault.s.hosts.map { it.id }.toSet()); assertEquals("Dracula", Vault.s.settings.theme)
        Vault.deleteHost("new"); sync(); assertEquals("put back only once", listOf("h1"), Vault.s.hosts.map { it.id })
        on(a); sync(); assertEquals("h1", Vault.s.hosts.single().id); assertEquals("pw", Secrets.get("host-pw-h1"))
    }

    @Test fun losingSecretsJsonClearsNothingElsewhere() {
        pair(); c.close(); File(b, "secrets.json").writeText("{broken"); on(b); assertFalse(c.ready)
        c.connect { GoogleDrive.connect(g::allow) }; wait("asks for the password") { c.need.value == SyncCenter.Need.ENTER }; idle(); enter(pw)
        assertEquals(listOf("pw", "PEM-secret", "pp"), listOf("host-pw-h1", "key-k1", "key-pp-k1").map(Secrets::get))
        on(a); sync(); assertEquals("pw", Secrets.get("host-pw-h1")); assertEquals("PEM-secret", Secrets.get("key-k1"))
        assertEquals(1, b.list()!!.count { it.startsWith("secrets-unreadable-") })
    }

    @Test fun deletingMostOfTheVaultAsksFirst() {
        connect(a, auto = true); enter(pw); val six = (1..6).map { Host("h$it", "H$it") }
        val patches = { g.calls.count { it.startsWith("PATCH") } }
        c.setAuto(false); Vault.update { it.copy(hosts = six) }; sync(); c.setAuto(true); idle(); val n = patches()
        Vault.update { it.copy(hosts = emptyList()) }; wait("asks") { c.confirmDelete.value != null }; idle()
        assertEquals(6, c.confirmDelete.value!!.first); assertTrue(c.status.value, c.status.value.startsWith("Sync paused")); assertEquals(n, patches())
        val calls = g.calls.size; Vault.upsertHost(Host("new")); Thread.sleep(80); assertEquals("automatic sync waits", calls, g.calls.size)
        Vault.update { it.copy(hosts = six) }; sync(); assertNull("added back", c.confirmDelete.value)
        c.setAuto(false); Vault.update { it.copy(hosts = emptyList()) }; c.syncNow(); idle(); assertNotNull(c.confirmDelete.value)
        c.keepVault(); idle(); assertNull(c.confirmDelete.value); assertEquals(six.map { it.id }.toSet(), Vault.s.hosts.map { it.id }.toSet())
        assertEquals("6 items put back on this device. Nothing was deleted anywhere.", c.status.value)
        Vault.update { it.copy(hosts = emptyList()) }; c.syncNow(); idle(); assertNotNull(c.confirmDelete.value)
        c.confirmDeletes(); idle(); assertNull(c.confirmDelete.value); assertTrue(c.status.value, c.status.value.startsWith("Up to date"))
        connect(b); enter(pw); assertTrue(Vault.s.hosts.isEmpty())
    }

    @Test fun offlineIsJustAMessage() {
        connect(a); enter(pw); g.close(); c.syncNow(); idle()
        assertTrue(c.status.value, c.status.value.contains("internet")); assertTrue(c.ready)
    }
}
