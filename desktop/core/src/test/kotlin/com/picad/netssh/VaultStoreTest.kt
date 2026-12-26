package com.picad.netssh

import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.concurrent.thread

class VaultStoreTest {
    @get:Rule val tmp = TemporaryFolder()
    private val dir get() = tmp.root
    private val file get() = File(dir, "vault.json")
    @Before fun start() { Vault.onChange = null; Secrets.onChange = null; Secrets.init(dir, protectorFor(dir)); Vault.init(dir) }

    @Test fun savesAndReloads() {
        val h = Host(label = "Web", hostname = "10.0.0.1", username = "root"); Vault.upsertHost(h)
        Vault.upsertHost(h.copy(port = 2222)); Vault.init(dir)
        assertEquals(listOf(h.copy(port = 2222)), Vault.s.hosts)
        assertFalse(File(dir, "vault.json.tmp").exists())
    }

    @Test fun oldVaultWithoutNewerFields() {
        file.writeText("""{"hosts":[{"id":"h1","hostname":"a.example"}],"keys":[{"id":"k1","label":"K","type":"ed25519","publicKey":"p"}],"settings":{"theme":"Dracula"},"future":1}""")
        Vault.init(dir)
        assertEquals(Host(id = "h1", hostname = "a.example"), Vault.s.hosts.single()); assertEquals(Settings(theme = "Dracula"), Vault.s.settings)
        assertEquals(emptyMap<String, String>(), Vault.s.groups)
    }

    @Test fun unreadableFileIsKept() {
        file.writeText("{broken"); Vault.init(dir); assertEquals(Snapshot(), Vault.s)
        Vault.upsertHost(Host(hostname = "new"))
        assertEquals("{broken", dir.listFiles()!!.single { it.name.startsWith("vault-unreadable-") }.readText())
        Vault.init(dir); assertEquals("new", Vault.s.hosts.single().hostname)
    }

    @Test fun failedWriteChangesNothing() {
        Vault.upsertHost(Host(hostname = "a")); val before = Vault.s; val text = file.readText()
        val block = File(dir, "vault.json.tmp").apply { mkdir() }                     // writing the temporary file fails
        assertTrue(runCatching { Vault.upsertHost(Host(hostname = "b")) }.isFailure)
        assertEquals(before, Vault.s); assertEquals(text, file.readText()); block.delete()
    }

    @Test fun onChangeOnlyForRealChanges() {
        var n = 0; Vault.onChange = { n++ }
        Vault.update { it }; Vault.update { it.copy(hosts = emptyList()) }; assertEquals(0, n)
        Vault.upsertHost(Host(hostname = "a")); assertEquals(1, n); Vault.onChange = null
    }

    @Test fun deleteHostTakesItsSecretAndForwards() {
        val h = Host(hostname = "a"); Vault.upsertHost(h); Secrets.set(h.passwordAccount, "pw")
        Vault.update { it.copy(forwards = listOf(PortForward(label = "f", hostId = h.id, localPort = 1, remoteHost = "x", remotePort = 2))) }
        Vault.deleteHost(h.id)
        assertTrue(Vault.s.hosts.isEmpty() && Vault.s.forwards.isEmpty()); assertFalse(Secrets.has(h.passwordAccount))
    }

    @Test fun updatesFromManyThreads() {
        (1..4).map { t -> thread { repeat(25) { Vault.upsertHost(Host(id = "$t-$it")) } } }.forEach { it.join() }
        assertEquals(100, Vault.s.hosts.size); Vault.init(dir); assertEquals(100, Vault.s.hosts.size)
    }
}
