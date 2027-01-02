package com.picad.netssh

// Android side of sync v2: maps the Vault (Model.kt) and Secrets to v2 records and back.
// Field names follow docs/sync-v2-format.md in the iOS repo.

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.serialization.json.*
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch

object AndroidVaultAdapter : VaultAdapter {
    private val kinds = setOf("host", "group", "key", "identity", "snippet", "forward", "known", "settings")

    private val forwardKinds = setOf("local", "remote", "dynamic")

    /** A record this version can't show, such as a new kind of forward, is kept and passed on. */
    override fun understands(r: Rec): Boolean = r.kind in kinds && (r.kind != "forward" || r.deleted || (r.data?.s("kind") ?: "local") in forwardKinds)

    /** Earlier test versions of 1.1 kept remote and dynamic forwards in the ledger without showing them. These are the ones to put in the
     *  vault before the first merge, or it would take them for deleted and delete them on every device. */
    internal fun hiddenForwards(ledger: List<Rec>, present: Set<String>) = SyncMerge.lost(ledger, present, ::understands).filter { it.kind == "forward" && (it.data?.s("kind") ?: "local") != "local" }

    private fun JsonObjectBuilder.str(k: String, v: String?) { put(k, v?.let(::JsonPrimitive) ?: JsonNull) }
    private fun JsonObject.s(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
    private fun JsonObject.i(k: String, d: Int) = (this[k] as? JsonPrimitive)?.intOrNull ?: d
    private fun JsonObject.num(k: String) = (this[k] as? JsonPrimitive)?.intOrNull
    private fun JsonObject.flag(k: String) = (this[k] as? JsonPrimitive)?.booleanOrNull
    private fun JsonObject.b(k: String, d: Boolean) = (this[k] as? JsonPrimitive)?.booleanOrNull ?: d
    private fun id(x: String?) = x?.lowercase()

    private fun groupIds(s: Snapshot): Map<String, String> {   // name -> id
        val m = s.groups.entries.associate { (id, name) -> name to id }.toMutableMap()
        s.hosts.map { it.group }.filter { it.isNotBlank() && it !in m }.forEach { m[it] = SyncCrypto.groupId(it) }
        return m
    }

    override fun snapshot(): Pair<Map<String, JsonObject>, Set<String>> {
        val s = Vault.s; val out = LinkedHashMap<String, JsonObject>(); val present = HashSet<String>()
        val gid = groupIds(s)
        gid.forEach { (name, id) -> out["group/$id"] = buildJsonObject { put("name", name) } }
        s.hosts.forEach { h ->
            out["host/${id(h.id)}"] = buildJsonObject {
                put("label", h.label); put("hostname", h.hostname); put("port", h.port); put("username", h.username)
                str("groupId", gid[h.group]); str("keyId", id(h.keyId)); str("jumpHostId", id(h.jumpHostId)); str("startupSnippetId", id(h.startupSnippetId))
                str("password", Secrets.get(h.passwordAccount)); str("identityId", id(h.identityId))
                // Only what was set, so a device that doesn't know them yet doesn't clear them.
                h.desktopPort?.let { put("desktopPort", it) }; h.desktopViewOnly?.let { put("desktopViewOnly", it) }; h.desktopQuality?.let { put("desktopQuality", it) }
            }
        }
        s.keys.forEach { k ->
            present += "key/${id(k.id)}"
            val pk = Secrets.get(k.secretAccount) ?: return@forEach
            out["key/${id(k.id)}"] = buildJsonObject {
                put("label", k.label); put("type", k.type); put("publicKey", k.publicKey); put("privateKey", pk); str("passphrase", Secrets.get(k.passphraseAccount))
            }
        }
        s.identities.forEach { i -> out["identity/${id(i.id)}"] = buildJsonObject { put("label", i.label); put("username", i.username); str("keyId", id(i.keyId)); str("password", Secrets.get(i.passwordAccount)) } }
        s.snippets.forEach { n -> out["snippet/${id(n.id)}"] = buildJsonObject { put("name", n.name); put("script", n.script) } }
        s.forwards.forEach { f ->
            out["forward/${id(f.id)}"] = buildJsonObject {
                put("label", f.label); put("kind", f.kind); str("hostId", id(f.hostId)); put("localPort", f.localPort)
                put("destination", f.remoteHost); put("destinationPort", f.remotePort); put("enabled", f.enabled)
            }
        }
        s.knownHosts.forEach { k -> out["known/${k.host.lowercase()}"] = buildJsonObject { put("host", k.host); put("keyType", k.type); put("fingerprint", k.fingerprint) } }
        s.settings.let { st ->
            out["settings/app"] = buildJsonObject { put("theme", st.theme); put("fontSize", st.fontSize); put("uiStyle", st.uiStyle); put("appearance", st.appearance) }
        }
        present += out.keys
        return out to present
    }

    override fun apply(records: List<Rec>) {
        if (records.isEmpty()) return
        // Secrets first (off the main thread), then one Vault update on the main thread.
        for (r in records) {
            val d = r.data
            when (r.kind) {
                "host" -> { Secrets.set("host-pw-${r.id}", if (r.deleted || d == null) null else d.s("password")); if (r.deleted) Secrets.set("host-vnc-${r.id}", null) }
                "identity" -> Secrets.set("id-pw-${r.id}", if (r.deleted || d == null) null else d.s("password"))
                "key" -> if (r.deleted || d == null) { Secrets.set("key-${r.id}", null); Secrets.set("key-pp-${r.id}", null) }
                         else { Secrets.set("key-${r.id}", d.s("privateKey")); Secrets.set("key-pp-${r.id}", d.s("passphrase")) }
            }
        }
        onMain {
            Vault.update { s0 ->
                var s = s0
                fun live(r: Rec) = !r.deleted && r.data != null && understands(r)
                // Groups before hosts, so host.groupId resolves to a name.
                val groups = s.groups.toMutableMap()
                for (r in records.filter { it.kind == "group" }) {
                    val old = groups[r.id]
                    if (live(r)) {
                        val name = r.data!!.s("name") ?: ""
                        groups[r.id] = name
                        if (old != null && old != name) s = s.copy(hosts = s.hosts.map { if (it.group == old) it.copy(group = name) else it })
                    } else {
                        groups.remove(r.id)
                        if (old != null) s = s.copy(hosts = s.hosts.map { if (it.group == old) it.copy(group = "") else it })
                    }
                }
                s = s.copy(groups = groups)
                for (r in records) {
                    val d = r.data
                    fun <T> List<T>.upsert(idOf: (T) -> String, item: T?) = filter { idOf(it).lowercase() != r.id } + listOfNotNull(item)
                    s = when (r.kind) {
                        "host" -> s.copy(hosts = s.hosts.upsert({ it.id }, if (live(r)) {
                            val old = s.hosts.firstOrNull { it.id.lowercase() == r.id }
                            Host(id = r.id, label = d!!.s("label") ?: "", hostname = d.s("hostname") ?: "", port = d.i("port", 22), username = d.s("username") ?: "",
                                keyId = d.s("keyId"), jumpHostId = d.s("jumpHostId"), group = d.s("groupId")?.let { groups[it] } ?: "",
                                startupSnippetId = d.s("startupSnippetId"), lastConnected = old?.lastConnected, identityId = d.s("identityId"),
                                desktopPort = d.num("desktopPort") ?: old?.desktopPort, desktopViewOnly = d.flag("desktopViewOnly") ?: old?.desktopViewOnly, desktopQuality = d.s("desktopQuality") ?: old?.desktopQuality)
                        } else null))
                        "key" -> s.copy(keys = s.keys.upsert({ it.id }, if (live(r)) SshKey(r.id, d!!.s("label") ?: "", d.s("type") ?: "", d.s("publicKey") ?: "") else null))
                        "identity" -> s.copy(identities = s.identities.upsert({ it.id }, if (live(r)) Identity(r.id, d!!.s("label") ?: "", d.s("username") ?: "", d.s("keyId")) else null))
                        "snippet" -> s.copy(snippets = s.snippets.upsert({ it.id }, if (live(r)) Snippet(r.id, d!!.s("name") ?: "", d.s("script") ?: "") else null))
                        "forward" -> s.copy(forwards = s.forwards.upsert({ it.id }, if (live(r)) PortForward(r.id, d!!.s("label") ?: "", d.s("hostId") ?: "",
                            d.i("localPort", 8080), d.s("destination") ?: "127.0.0.1", d.i("destinationPort", 80), d.b("enabled", true), d.s("kind") ?: "local") else null))
                        "known" -> s.copy(knownHosts = s.knownHosts.filter { it.host.lowercase() != r.id } +
                            listOfNotNull(if (live(r)) KnownHost(d!!.s("host") ?: r.id, d.s("keyType") ?: "", d.s("fingerprint") ?: "") else null))
                        "settings" -> if (live(r)) s.copy(settings = s.settings.copy(theme = d!!.s("theme") ?: s.settings.theme, fontSize = d.i("fontSize", s.settings.fontSize),
                            uiStyle = d.s("uiStyle") ?: s.settings.uiStyle, appearance = d.s("appearance") ?: s.settings.appearance)) else s
                        else -> s
                    }
                }
                s
            }
        }
    }

    private fun onMain(work: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) return work()
        val done = CountDownLatch(1); var err: Throwable? = null
        Handler(Looper.getMainLooper()).post { try { work() } catch (t: Throwable) { err = t } finally { done.countDown() } }
        done.await(); err?.let { throw it }
    }
}

object SyncV2Android {
    fun deviceId(ctx: Context): String {
        val p = ctx.getSharedPreferences("sync", Context.MODE_PRIVATE)
        return p.getString("device-id", null) ?: UUID.randomUUID().toString().also { p.edit().putString("device-id", it).apply() }
    }

    fun engine(ctx: Context, store: SyncStore): SyncEngine {
        val f = File(ctx.filesDir, "sync-ledger.nsv")
        val ledger = object : LedgerIO {
            override fun load() = f.takeIf { it.exists() }?.readText()
            override fun save(text: String) { val t = File(f.parentFile, "sync-ledger.tmp"); t.writeText(text); t.renameTo(f) }
        }
        return SyncEngine(store, deviceId(ctx), Build.MODEL ?: "Android", "android", AndroidVaultAdapter, ledger)
    }

    /** The vault key, kept with the other secrets (Android Keystore). */
    var key: ByteArray?
        get() = Secrets.get("sync-key-v2")?.let { SyncCrypto.unb64(it) }
        set(v) = Secrets.set("sync-key-v2", v?.let { SyncCrypto.b64(it) })
}
