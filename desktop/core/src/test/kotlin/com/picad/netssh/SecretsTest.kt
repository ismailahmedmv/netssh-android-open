package com.picad.netssh

import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.concurrent.thread

class SecretsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val dir get() = tmp.root
    private val file get() = File(dir, "secrets.json")
    @Before fun start() { Secrets.onChange = null; Secrets.init(dir, protectorFor(dir)) }

    @Test fun savesReloadsAndRemoves() {
        val pem = "-----BEGIN KEY-----\n" + "é0123456789".repeat(1500)         // far over the 2560 bytes of Credential Manager
        Secrets.set("key-1", pem); Secrets.set("host-pw-1", "hunter2")
        assertFalse(file.readText().contains("hunter2"))
        Secrets.init(dir, protectorFor(dir))
        assertEquals(pem, Secrets.get("key-1")); assertEquals("hunter2", Secrets.get("host-pw-1")); assertNull(Secrets.get("nope"))
        Secrets.set("key-1", null); Secrets.set("host-pw-1", "")
        Secrets.init(dir, protectorFor(dir))
        assertFalse(Secrets.has("key-1")); assertFalse(Secrets.has("host-pw-1"))
        assertEquals("no temporary files left", emptyList<String>(), dir.list()!!.filter { it.endsWith(".tmp") })
    }

    @Test fun valueThatCantBeDecryptedIsNullButKept() {
        Secrets.set("a", "one"); val before = file.readText()
        val other = object : Protector { override fun protect(plain: ByteArray) = plain; override fun unprotect(sealed: ByteArray) = error("another user") }
        Secrets.init(dir, other)
        assertNull(Secrets.get("a")); assertTrue(Secrets.unreadable("a")); assertEquals(before, file.readText())
        Secrets.set("b", "two")
        Secrets.init(dir, protectorFor(dir)); assertEquals("one", Secrets.get("a"))
    }

    @Test fun corruptFileIsKeptAside() {
        Secrets.set("a", "one"); val broken = file.readText().dropLast(5); file.writeText(broken)
        Secrets.init(dir, protectorFor(dir)); assertNull(Secrets.get("a"))
        Secrets.set("b", "two")
        assertEquals(broken, dir.listFiles()!!.single { it.name.startsWith("secrets-unreadable-") }.readText())
        assertEquals("two", Secrets.get("b"))
    }

    @Test fun failedProtectChangesNothing() {
        Secrets.set("a", "one"); val before = file.readText()
        Secrets.init(dir, object : Protector { override fun protect(plain: ByteArray) = error("no"); override fun unprotect(sealed: ByteArray) = error("no") })
        assertTrue(runCatching { Secrets.set("a", "two") }.isFailure); assertEquals(before, file.readText())
    }

    @Test fun manyThreads() {
        (1..4).map { t -> thread { repeat(10) { Secrets.set("s-$t-$it", "v$t$it") } } }.forEach { it.join() }
        Secrets.init(dir, protectorFor(dir))
        for (t in 1..4) for (i in 0..9) assertEquals("v$t$i", Secrets.get("s-$t-$i"))
    }

    @Test fun tellsAboutRealChangesOnly() {
        var n = 0; Secrets.onChange = { n++ }
        Secrets.set("host-pw-1", "x"); assertEquals(1, n)
        Secrets.set("host-pw-1", "x"); Secrets.set("host-pw-2", null); Secrets.set("sync-key", "k"); assertEquals(1, n)
        Secrets.set("host-pw-1", null); assertEquals(2, n)
        Secrets.onChange = null
    }

    @Test fun devKeyIsPrivateAndNeverUsedOnWindows() {
        assertTrue(runCatching { DevProtector(File(dir, "k"), windows = true) }.exceptionOrNull() is IllegalStateException)
        assumeFalse(AppDirs.isWindows)
        val key = File(dir, "dev.key"); assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(key.toPath())))
        val p = DevProtector(key); val sealed = p.protect("hi".toByteArray())
        assertEquals("hi", String(DevProtector(key).unprotect(sealed)))
        sealed[sealed.size - 1] = (sealed.last() + 1).toByte(); assertTrue(runCatching { p.unprotect(sealed) }.isFailure)
    }

    @Test fun appFolder() {
        assertEquals(File("/local", "NET SSH"), AppDirs.path(true, { if (it == "LOCALAPPDATA") "/local" else null }, "/home/x"))
        assertEquals(File("/home/x/.local/share/netssh"), AppDirs.path(false, { null }, "/home/x"))
    }
}
