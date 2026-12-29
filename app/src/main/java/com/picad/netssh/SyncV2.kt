package com.picad.netssh

// NET SSH sync v2: format, crypto and merge. Pure JVM code (no Android imports) so the Windows/Linux
// desktop app can reuse it. The contract is docs/sync-v2-format.md in the iOS repo; the shared test files
// are in app/src/test/resources/sync-v2 (copied from the iOS repo's testdata/sync-v2).

import kotlinx.serialization.json.*
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

object SyncCrypto {
    const val ITER = 210_000
    const val CHECK = "netssh-vault-check"
    const val HEADER = "vault.json"
    private val rng = SecureRandom()
    private val b64 = Base64.getEncoder()
    private val unb64 = Base64.getDecoder()

    /** What a header may ask for (docs/sync-v2-format.md). It comes from cloud storage, so it can't be trusted to ask for enough. */
    private val ITERS = ITER..5_000_000
    private const val MIN_SALT = 16

    /** Throws when the settings are out of range. */
    fun derive(password: String, salt: ByteArray, iter: Int = ITER): ByteArray {
        require(iter in ITERS && salt.size >= MIN_SALT) { "Sync key settings out of range" }
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(PBEKeySpec(password.toCharArray(), salt, iter, 256)).encoded
    }

    fun seal(key: ByteArray, plain: ByteArray, aad: String, iv: ByteArray = ByteArray(12).also { rng.nextBytes(it) }): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv)); c.updateAAD(aad.toByteArray())
        return "v2." + b64.encodeToString(iv) + "." + b64.encodeToString(c.doFinal(plain))
    }

    /** Returns null if the text isn't v2, or the key or name is wrong. */
    fun unseal(key: ByteArray, sealed: String, aad: String): ByteArray? = runCatching {
        val p = sealed.trim().split("."); require(p.size == 3 && p[0] == "v2")
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, unb64.decode(p[1]))); c.updateAAD(aad.toByteArray())
        c.doFinal(unb64.decode(p[2]))
    }.getOrNull()

    fun newHeader(password: String): Pair<String, ByteArray> {
        val salt = ByteArray(16).also { rng.nextBytes(it) }; val key = derive(password, salt)
        val h = buildJsonObject { put("v", 2); put("kdf", "pbkdf2-sha256"); put("iter", ITER); put("salt", b64.encodeToString(salt)); put("check", seal(key, CHECK.toByteArray(), HEADER)) }
        return h.toString() to key
    }

    /** The vault key if [password] is right for this header, else null. */
    fun open(header: String, password: String): ByteArray? {
        val h = Json.parseToJsonElement(header).jsonObject
        if (h["v"]?.jsonPrimitive?.int != 2 || h["kdf"]?.jsonPrimitive?.content != "pbkdf2-sha256") return null
        val salt = runCatching { unb64.decode(h["salt"]!!.jsonPrimitive.content) }.getOrNull() ?: return null
        val iter = h["iter"]?.jsonPrimitive?.intOrNull ?: return null
        if (iter !in ITERS || salt.size < MIN_SALT) return null
        val key = derive(password, salt, iter)
        return if (checks(header, key)) key else null
    }
    fun checks(header: String, key: ByteArray): Boolean {
        val h = Json.parseToJsonElement(header).jsonObject
        return unseal(key, h["check"]?.jsonPrimitive?.content ?: return false, HEADER)?.let { String(it) == CHECK } == true
    }

    fun b64(bytes: ByteArray): String = b64.encodeToString(bytes)
    fun unb64(text: String): ByteArray = unb64.decode(text)

    /** Group ids derived from a name, identical to Swift's groupID(name:). UUID v3 (MD5) of "group:<name>". */
    fun groupId(name: String): String = java.util.UUID.nameUUIDFromBytes("group:$name".toByteArray()).toString()
}

data class Rec(val kind: String, val id: String, val updatedAt: Long, val by: String, val deleted: Boolean, val data: JsonObject? = null) {
    val key get() = "$kind/$id"
    fun beats(o: Rec): Boolean = when {
        updatedAt != o.updatedAt -> updatedAt > o.updatedAt
        deleted != o.deleted -> deleted
        else -> by > o.by
    }
    fun sameVersion(o: Rec) = updatedAt == o.updatedAt && by == o.by && deleted == o.deleted
    fun toJson(): JsonObject = buildJsonObject {
        put("kind", kind); put("id", id); put("updatedAt", updatedAt); put("by", by); put("deleted", deleted)
        if (!deleted) put("data", data ?: JsonObject(emptyMap()))
    }
    companion object {
        fun from(o: JsonObject) = Rec(o["kind"]!!.jsonPrimitive.content, o["id"]!!.jsonPrimitive.content.lowercase(), o["updatedAt"]!!.jsonPrimitive.long,
            o["by"]?.jsonPrimitive?.content ?: "", o["deleted"]?.jsonPrimitive?.boolean ?: false, o["data"] as? JsonObject)
    }
}

/** Sorted-key JSON, used to tell whether an item changed since the last sync. */
fun canon(e: JsonElement?): String = when (e) {
    null, is JsonNull -> "null"
    is JsonObject -> e.keys.sorted().joinToString(",", "{", "}") { JsonPrimitive(it).toString() + ":" + canon(e[it]) }
    is JsonArray -> e.joinToString(",", "[", "]") { canon(it) }
    is JsonPrimitive -> e.toString()
}

object SyncMerge {
    const val TOMB_TTL = 180L * 86_400_000
    class Result(val winners: List<Rec>, val apply: List<Rec>)

    /**
     * [understands]: whether this app can show a record (its kind, and for some kinds its content). Records it
     * can't show are kept unchanged and written back, never deleted. [local]: key ("kind/id") -> data the app has now.
     * [present]: every key the app has, including ones it can't sync (a key without its private key).
     */
    fun merge(device: String, now: Long, understands: (Rec) -> Boolean, local: Map<String, JsonObject>, present: Set<String>, ledger: List<Rec>, remotes: List<Rec>): Result {
        val led = ledger.associateBy { it.key }
        val remoteKeys = remotes.map { it.key }.toSet()
        val mine = LinkedHashMap<String, Rec>()
        for ((key, data) in local) {
            val (kind, id) = key.split("/", limit = 2)
            val l = led[key]
            val merged = JsonObject((if (l != null && !l.deleted) l.data.orEmpty() else emptyMap()) + data)
            mine[key] = when {
                l != null && !l.deleted && canon(l.data) == canon(merged) -> l.copy(data = merged)
                l == null && key in remoteKeys -> Rec(kind, id, 0, device, false, merged)
                else -> Rec(kind, id, now, device, false, merged)
            }
        }
        for ((key, l) in led) {
            if (key in mine) continue
            mine[key] = when {
                l.deleted || !understands(l) || key in present -> l
                else -> Rec(l.kind, l.id, now, device, true)
            }
        }
        val win = LinkedHashMap(mine)
        for (r in remotes) { val w = win[r.key]; if (w == null || r.beats(w)) win[r.key] = r }
        val apply = win.values.filter { w ->
            val m = mine[w.key]
            !(m != null && w.sameVersion(m)) && !(w.deleted && w.key !in present)
        }.sortedBy { it.key }
        val winners = win.values.filter { !(it.deleted && now - it.updatedAt > TOMB_TTL) }.sortedBy { it.key }
        return Result(winners, apply)
    }

    /**
     * After this device lost its vault (file missing or unreadable), the merge would take every item in the ledger
     * that the app no longer has for a deletion, and delete it on every device. These are the live ledger records to
     * put back first: the ones the app can show but doesn't have, plus settings (always there, but reset to defaults).
     */
    fun lost(ledger: List<Rec>, present: Set<String>, understands: (Rec) -> Boolean): List<Rec> =
        ledger.filter { !it.deleted && it.data != null && understands(it) && (it.key !in present || it.kind == "settings") }
}

/** Where the vault files live: Google Drive's app folder, or a folder/memory store in tests. */
interface SyncStore {
    fun list(): List<String>
    fun read(name: String): String?
    fun write(name: String, text: String)
    fun delete(name: String)
}

class MemoryStore : SyncStore {
    val files = sortedMapOf<String, String>()
    override fun list() = files.keys.toList()
    override fun read(name: String) = files[name]
    override fun write(name: String, text: String) { files[name] = text }
    override fun delete(name: String) { files.remove(name) }
}

/** The app's side: turns its data into records and applies winning records back. */
interface VaultAdapter {
    /** Whether the app can show this record. Others are kept and passed on unchanged. */
    fun understands(r: Rec): Boolean
    /** key -> data for every item that can sync, and the keys of every item the app has. */
    fun snapshot(): Pair<Map<String, JsonObject>, Set<String>>
    /** Create or update each live record the app understands. Delete the local item for a tombstone, and also for a
     *  record it doesn't understand (the record itself is kept in the vault and the ledger). */
    fun apply(records: List<Rec>)
}

/** Stores this device's ledger (sealed with the vault key). */
interface LedgerIO { fun load(): String?; fun save(text: String) }

class SyncEngine(
    private val store: SyncStore, private val device: String, private val deviceName: String, private val platform: String,
    private val adapter: VaultAdapter, private val ledgerIO: LedgerIO, private val clock: () -> Long = System::currentTimeMillis,
) {
    class Report(val applied: Int, val total: Int, val devices: Int, val unreadable: List<String>)
    class NeedsPassword(val firstDevice: Boolean) : Exception(if (firstDevice) "Create a sync password." else "Enter your sync password.")
    /** This sync would delete [deletions] of the [total] items this device last synced. Nothing was changed; ask the user,
     *  then call sync again with allowMassDelete = true. */
    class NeedsConfirm(val deletions: Int, val total: Int) : Exception("This sync would delete $deletions of your $total items.")

    companion object {
        /** Ask first when one sync turns more than half of the live items, and at least 5, into deletions made here. */
        fun isMassDelete(deletions: Int, total: Int) = deletions >= 5 && deletions * 2 > total
    }

    val ownFile get() = "dev-$device.nsv"

    /** Opens or creates the vault with a password and returns the key to keep on this device. Null = wrong password. */
    fun unlock(password: String): ByteArray? {
        val h = store.read(SyncCrypto.HEADER)
        if (h != null) return SyncCrypto.open(h, password)
        val (header, key) = SyncCrypto.newHeader(password); store.write(SyncCrypto.HEADER, header); return key
    }

    /** The records as of this device's last sync. Empty if there is no ledger or it can't be read (no deletions follow from that). */
    fun ledger(key: ByteArray): List<Rec> = runCatching {
        ledgerIO.load()?.let { SyncCrypto.unseal(key, it, "ledger") }?.let { Json.parseToJsonElement(String(it)).jsonArray.map { r -> Rec.from(r.jsonObject) } }
    }.getOrNull() ?: emptyList()

    /** One full sync. Throws [NeedsPassword] if [key] is missing or no longer matches the vault. */
    fun sync(key: ByteArray?, allowMassDelete: Boolean = false): Report {
        val header = store.read(SyncCrypto.HEADER) ?: throw NeedsPassword(true)
        if (key == null || !SyncCrypto.checks(header, key)) throw NeedsPassword(false)
        val now = clock()
        val remotes = ArrayList<Rec>(); val unreadable = ArrayList<String>(); val stale = ArrayList<String>(); var devices = 1
        val names = store.list()
        for (name in names) {
            if (!name.startsWith("dev-") || !name.endsWith(".nsv") || name == ownFile) continue
            val plain = store.read(name)?.let { SyncCrypto.unseal(key, it, name) }
            // A file that doesn't open, or has a record this version can't read, is skipped as a whole (and never
            // deleted), so one bad file can't stop sync or count as deletions. Like iOS, which decodes the file at once.
            val f = plain?.let { p -> runCatching {
                val o = Json.parseToJsonElement(String(p)).jsonObject
                Pair(o["records"]?.jsonArray?.map { Rec.from(it.jsonObject) } ?: emptyList(), o["writtenAt"]?.jsonPrimitive?.long ?: now)
            }.getOrNull() }
            if (f == null) { unreadable += name; continue }
            remotes += f.first
            devices++
            if (now - f.second > 90L * 86_400_000) stale += name
        }
        val ledger = ledger(key)
        val (local, present) = adapter.snapshot()
        val r = SyncMerge.merge(device, now, adapter::understands, local, present, ledger, remotes)
        if (!allowMassDelete) {
            val live = ledger.filter { !it.deleted }.map { it.key }.toSet()
            val deletions = r.winners.count { it.deleted && it.by == device && it.updatedAt == now && it.key in live }
            if (isMassDelete(deletions, live.size)) throw NeedsConfirm(deletions, live.size)
        }
        adapter.apply(r.apply)
        val recs = JsonArray(r.winners.map { it.toJson() })
        // Nothing changed anywhere: don't rewrite our file (keeps automatic sync cheap).
        if (r.apply.isEmpty() && stale.isEmpty() && ownFile in names && canon(recs) == canon(JsonArray(ledger.map { it.toJson() })))
            return Report(0, r.winners.count { !it.deleted }, devices, unreadable)
        val file = buildJsonObject { put("v", 2); put("device", device); put("name", deviceName); put("platform", platform); put("writtenAt", now); put("records", recs) }
        store.write(ownFile, SyncCrypto.seal(key, file.toString().toByteArray(), ownFile))
        ledgerIO.save(SyncCrypto.seal(key, recs.toString().toByteArray(), "ledger"))
        stale.forEach { store.delete(it) }
        return Report(r.apply.size, r.winners.count { !it.deleted }, devices, unreadable)
    }
}
