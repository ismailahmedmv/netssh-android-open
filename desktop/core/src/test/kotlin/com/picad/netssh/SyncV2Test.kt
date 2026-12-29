package com.picad.netssh

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Checks the shared SyncV2.kt on desktop. Same tests and test files as in the Android app: keep the two in step. */
class SyncV2Test {
    private fun res(name: String) = javaClass.classLoader!!.getResource("sync-v2/$name")!!.readText()
    private val fixture = Json.parseToJsonElement(res("fixture.json")).jsonObject
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @Test fun headerOpensWithPassword() {
        val key = SyncCrypto.open(res("vault.json"), fixture["password"]!!.jsonPrimitive.content)
        assertNotNull(key); assertEquals(fixture["keyHex"]!!.jsonPrimitive.content, hex(key!!))
        assertNull(SyncCrypto.open(res("vault.json"), "wrong password"))
    }

    /** The header lies in cloud storage. Whatever it says, the key must be as strong as the format promises. */
    @Test fun headerCantAskForAWeakKey() {
        val salt = ByteArray(16) { 7 }
        fun header(iter: Int?, kdf: String, salt: ByteArray, key: ByteArray) = buildJsonObject {
            put("v", 2); put("kdf", kdf); if (iter != null) put("iter", iter); put("salt", SyncCrypto.b64(salt))
            put("check", SyncCrypto.seal(key, SyncCrypto.CHECK.toByteArray(), SyncCrypto.HEADER))
        }.toString()
        fun weak(iter: Int, salt: ByteArray) = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(javax.crypto.spec.PBEKeySpec("pw".toCharArray(), salt, iter, 256)).encoded
        val good = SyncCrypto.derive("pw", salt)
        assertArrayEquals(good, SyncCrypto.open(header(SyncCrypto.ITER, "pbkdf2-sha256", salt, good), "pw"))
        for (n in listOf(1, 1000, SyncCrypto.ITER - 1)) assertNull("$n", SyncCrypto.open(header(n, "pbkdf2-sha256", salt, weak(n, salt)), "pw"))
        for (n in listOf(Int.MIN_VALUE, -1, 0, 5_000_001, Int.MAX_VALUE, null)) assertNull("$n", SyncCrypto.open(header(n, "pbkdf2-sha256", salt, good), "pw"))
        assertNull(SyncCrypto.open(header(SyncCrypto.ITER, "none", salt, good), "pw"))
        val short = ByteArray(8) { 7 }
        assertNull(SyncCrypto.open(header(SyncCrypto.ITER, "pbkdf2-sha256", short, weak(SyncCrypto.ITER, short)), "pw"))
    }

    @Test fun deviceFileUnseals() {
        val key = SyncCrypto.open(res("vault.json"), fixture["password"]!!.jsonPrimitive.content)!!
        val name = fixture["deviceFile"]!!.jsonPrimitive.content
        val plain = SyncCrypto.unseal(key, res(name), name)!!
        assertEquals(canon(Json.parseToJsonElement(res("expected-device.json"))), canon(Json.parseToJsonElement(String(plain))))
        assertNull("a file renamed must not open", SyncCrypto.unseal(key, res(name), "dev-other.nsv"))
    }

    @Test fun groupIdMatchesReference() = assertEquals(fixture["groupUuidServers"]!!.jsonPrimitive.content, SyncCrypto.groupId("Servers"))

    @Test fun mergeCases() {
        for (c in Json.parseToJsonElement(res("merge-cases.json")).jsonArray.map { it.jsonObject }) {
            val kinds = c["kinds"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet()
            val r = SyncMerge.merge(c["device"]!!.jsonPrimitive.content, c["now"]!!.jsonPrimitive.long, { it.kind in kinds },
                c["local"]!!.jsonObject.mapValues { it.value.jsonObject }, c["present"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet(),
                c["ledger"]!!.jsonArray.map { Rec.from(it.jsonObject) }, c["remotes"]!!.jsonArray.map { Rec.from(it.jsonObject) })
            val name = c["name"]!!.jsonPrimitive.content
            assertEquals(name, canon(c["expectWinners"]), canon(JsonArray(r.winners.map { it.toJson() })))
            assertEquals(name, c["expectApply"]!!.jsonArray.map { it.jsonPrimitive.content }, r.apply.map { it.key })
        }
    }

    /** A fake app: a map of key -> data. */
    private class FakeApp(val kinds: Set<String> = setOf("host", "snippet")) : VaultAdapter {
        val items = sortedMapOf<String, JsonObject>()
        override fun understands(r: Rec) = r.kind in kinds
        override fun snapshot() = items.toMap() to items.keys.toSet()
        override fun apply(records: List<Rec>) = records.forEach { if (it.deleted || !understands(it)) items.remove(it.key) else items[it.key] = it.data!! }
    }
    private class MemLedger : LedgerIO { var t: String? = null; override fun load() = t; override fun save(text: String) { t = text } }
    private fun host(label: String) = buildJsonObject { put("label", label); put("hostname", "h"); put("port", 22) }

    @Test fun twoDevicesAddEditDelete() {
        val store = MemoryStore(); var clock = 1_000L
        val a = FakeApp(); val b = FakeApp()
        val ea = SyncEngine(store, "a", "A", "ios", a, MemLedger()) { clock }
        val eb = SyncEngine(store, "b", "B", "android", b, MemLedger()) { clock }
        val key = ea.unlock("pw-123456")!!
        assertArrayEquals(key, eb.unlock("pw-123456")); assertNull(eb.unlock("nope"))

        a.items["host/1"] = host("Contabo"); ea.sync(key)
        clock += 10; eb.sync(key)
        assertEquals("Contabo", b.items["host/1"]!!["label"]!!.jsonPrimitive.content)

        clock += 10; b.items["host/1"] = host("Contabo VPS"); eb.sync(key)      // edit on B
        clock += 10; ea.sync(key)
        assertEquals("Contabo VPS", a.items["host/1"]!!["label"]!!.jsonPrimitive.content)

        clock += 10; a.items.remove("host/1"); b.items["snippet/9"] = buildJsonObject { put("name", "df") }
        ea.sync(key); clock += 10; eb.sync(key); clock += 10; ea.sync(key)       // delete on A, add on B
        assertNull(b.items["host/1"]); assertNotNull(a.items["snippet/9"])
        assertEquals(setOf("vault.json", "dev-a.nsv", "dev-b.nsv"), store.list().toSet())
    }

    @Test fun reinstalledDeviceDoesNotOverwriteNewerEdits() {
        val store = MemoryStore(); var clock = 1_000L
        val a = FakeApp(); val ea = SyncEngine(store, "a", "A", "ios", a, MemLedger()) { clock }
        val key = ea.unlock("pw-123456")!!
        a.items["host/1"] = host("New name"); ea.sync(key)
        clock += 1_000_000
        val c = FakeApp().apply { items["host/1"] = host("Old name") }           // stale local copy, empty ledger
        SyncEngine(store, "c", "C", "android", c, MemLedger()) { clock }.sync(key)
        assertEquals("New name", c.items["host/1"]!!["label"]!!.jsonPrimitive.content)
    }

    @Test fun recordsAnAppCantShowArePassedOn() {
        val store = MemoryStore(); var clock = 1_000L
        val ios = FakeApp(setOf("host", "identity")); val droid = FakeApp(setOf("host"))
        val ei = SyncEngine(store, "i", "I", "ios", ios, MemLedger()) { clock }
        val ed = SyncEngine(store, "d", "D", "android", droid, MemLedger()) { clock }
        val key = ei.unlock("pw-123456")!!
        ios.items["identity/7"] = buildJsonObject { put("username", "root") }; ei.sync(key)
        clock += 10; ed.sync(key)
        clock += 10; store.delete("dev-i.nsv")                                   // only Android's copy is left
        val fresh = FakeApp(setOf("host", "identity"))
        SyncEngine(store, "n", "N", "ios", fresh, MemLedger()) { clock }.sync(key)
        assertEquals("root", fresh.items["identity/7"]!!["username"]!!.jsonPrimitive.content)
    }

    @Test fun wrongKeyAsksForPassword() {
        val store = MemoryStore(); val e = SyncEngine(store, "a", "A", "ios", FakeApp(), MemLedger())
        assertTrue(runCatching { e.sync(null) }.exceptionOrNull() is SyncEngine.NeedsPassword)
        e.unlock("pw-123456")
        assertTrue(runCatching { e.sync(ByteArray(32)) }.exceptionOrNull() is SyncEngine.NeedsPassword)
    }

    /** Two devices that share 2 hosts, a snippet and a deletion, then device A loses its vault but keeps its ledger. */
    private fun lostVault(restore: Boolean): FakeApp {
        val store = MemoryStore(); var clock = 1_000L
        val a = FakeApp(); val b = FakeApp()
        val la = MemLedger()
        val ea = SyncEngine(store, "a", "A", "ios", a, la) { clock }
        val eb = SyncEngine(store, "b", "B", "android", b, MemLedger()) { clock }
        val key = ea.unlock("pw-123456")!!
        a.items["host/1"] = host("One"); a.items["host/2"] = host("Two"); a.items["host/3"] = host("Gone")
        b.items["snippet/9"] = buildJsonObject { put("name", "df") }
        ea.sync(key); clock += 10; eb.sync(key); clock += 10; ea.sync(key)
        clock += 10; a.items.remove("host/3"); ea.sync(key); clock += 10; eb.sync(key)   // a real deletion stays deleted
        clock += 10; a.items.clear()                                                       // vault.json lost or unreadable
        if (restore) a.apply(SyncMerge.lost(ea.ledger(key), a.snapshot().second, a::understands))
        ea.sync(key); clock += 10; eb.sync(key)
        return b
    }

    @Test fun lostVaultWithoutRestoreDeletesEverywhere() =
        assertEquals("documents the bug this guards against", emptySet<String>(), lostVault(restore = false).items.keys)

    @Test fun lostVaultIsPutBackFromTheLedger() =
        assertEquals(setOf("host/1", "host/2", "snippet/9"), lostVault(restore = true).items.keys)

    @Test fun fileWithAMalformedRecordCountsAsUnreadable() {
        val store = MemoryStore(); var clock = 1_000L
        val a = FakeApp(); val ea = SyncEngine(store, "a", "A", "ios", a, MemLedger()) { clock }
        val key = ea.unlock("pw-123456")!!
        a.items["host/1"] = host("One"); ea.sync(key)
        val bad = buildJsonObject { put("v", 2); put("device", "x"); put("writtenAt", clock)
            put("records", buildJsonArray { add(buildJsonObject { put("kind", "host"); put("id", "1"); put("updatedAt", "soon") }) }) }
        store.write("dev-x.nsv", SyncCrypto.seal(key, bad.toString().toByteArray(), "dev-x.nsv"))
        clock += 10
        val r = ea.sync(key)
        assertEquals(listOf("dev-x.nsv"), r.unreadable)
        assertEquals("One", a.items["host/1"]!!["label"]!!.jsonPrimitive.content)
        assertNotNull("never deleted", store.read("dev-x.nsv"))
    }

    @Test fun unreadableLedgerMeansNoDeletions() {
        val store = MemoryStore(); var clock = 1_000L
        val a = FakeApp(); val la = MemLedger(); val ea = SyncEngine(store, "a", "A", "ios", a, la) { clock }
        val b = FakeApp(); val eb = SyncEngine(store, "b", "B", "android", b, MemLedger()) { clock }
        val key = ea.unlock("pw-123456")!!
        a.items["host/1"] = host("One"); ea.sync(key); clock += 10; eb.sync(key)
        la.t = SyncCrypto.seal(key, "not json".toByteArray(), "ledger"); a.items.clear()
        clock += 10; ea.sync(key); clock += 10; eb.sync(key)
        assertEquals(setOf("host/1"), b.items.keys); assertEquals(setOf("host/1"), a.items.keys)
    }

    @Test fun massDeleteNeedsConfirmation() {
        val store = MemoryStore(); var clock = 1_000L
        val a = FakeApp(); val b = FakeApp()
        val ea = SyncEngine(store, "a", "A", "ios", a, MemLedger()) { clock }
        val eb = SyncEngine(store, "b", "B", "android", b, MemLedger()) { clock }
        val key = ea.unlock("pw-123456")!!
        for (i in 1..10) a.items["host/$i"] = host("H$i")
        ea.sync(key); clock += 10; eb.sync(key)
        clock += 10; for (i in 1..6) a.items.remove("host/$i")                   // 6 of 10: more than half
        val e = runCatching { ea.sync(key) }.exceptionOrNull()
        assertTrue(e is SyncEngine.NeedsConfirm); e as SyncEngine.NeedsConfirm
        assertEquals(6, e.deletions); assertEquals(10, e.total)
        clock += 10; eb.sync(key); assertEquals("nothing was written", 10, b.items.size)
        clock += 10; ea.sync(key, allowMassDelete = true); clock += 10; eb.sync(key)
        assertEquals(setOf("host/7", "host/8", "host/9", "host/10"), b.items.keys)
    }

    @Test fun smallOrHalfDeletesDontAsk() {
        assertFalse(SyncEngine.isMassDelete(4, 4)); assertFalse(SyncEngine.isMassDelete(5, 10)); assertTrue(SyncEngine.isMassDelete(5, 9))
        val store = MemoryStore(); var clock = 1_000L
        val a = FakeApp(); val ea = SyncEngine(store, "a", "A", "ios", a, MemLedger()) { clock }
        val key = ea.unlock("pw-123456")!!
        for (i in 1..10) a.items["host/$i"] = host("H$i")
        ea.sync(key); clock += 10; for (i in 1..5) a.items.remove("host/$i")
        ea.sync(key)                                                              // exactly half: no question
        assertEquals(5, a.items.size)
    }

    @Test fun deletionsFromOtherDevicesDontAsk() {
        val store = MemoryStore(); var clock = 1_000L
        val a = FakeApp(); val b = FakeApp()
        val ea = SyncEngine(store, "a", "A", "ios", a, MemLedger()) { clock }
        val eb = SyncEngine(store, "b", "B", "android", b, MemLedger()) { clock }
        val key = ea.unlock("pw-123456")!!
        for (i in 1..10) a.items["host/$i"] = host("H$i")
        ea.sync(key); clock += 10; eb.sync(key)
        clock += 10; b.items.clear(); eb.sync(key, allowMassDelete = true)           // confirmed on B
        clock += 10; ea.sync(key)                                                   // A just follows
        assertTrue(a.items.isEmpty())
    }
}
