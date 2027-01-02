package com.picad.netssh

// Desktop side of sync v2: maps the Vault (Model.kt) and Secrets to v2 records and back.
// Field names follow docs/sync-v2-format.md in the iOS repo. Same job as AndroidVaultAdapter.

import kotlinx.serialization.json.*

object DesktopVaultAdapter : VaultAdapter {
    private val kinds = setOf("host", "group", "key", "identity", "snippet", "forward", "known", "settings")

    /** No remote/dynamic forwards: those records are kept and passed on. */
    override fun understands(r: Rec): Boolean = r.kind in kinds && (r.kind != "forward" || r.deleted || (r.data?.s("kind") ?: "local") == "local")

    private fun JsonObjectBuilder.str(k: String, v: String?) { put(k, v?.let(::JsonPrimitive) ?: JsonNull) }
    private fun JsonObject.s(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.ref(k: String) = id(s(k))
    private fun JsonObject.i(k: String, d: Int) = (this[k] as? JsonPrimitive)?.doubleOrNull?.toInt() ?: d
    private fun JsonObject.num(k: String) = (this[k] as? JsonPrimitive)?.intOrNull
    private fun JsonObject.flag(k: String) = (this[k] as? JsonPrimitive)?.booleanOrNull
    private fun JsonObject.b(k: String, d: Boolean) = (this[k] as? JsonPrimitive)?.booleanOrNull ?: d
    private fun id(x: String?) = x?.lowercase()?.ifBlank { null }

    /**
     * Group name -> id. Hosts store the group by name. If two groups share a name, every device picks the smaller id.
     * A new name gets the id derived from it, unless that id belongs to a group that was renamed since.
     */
    private fun groupIds(s: Snapshot): Map<String, String> {
        val m = LinkedHashMap<String, String>(); val used = s.groups.keys.toMutableSet()
        s.groups.toSortedMap().forEach { (id, name) -> if (name.isNotBlank()) m.putIfAbsent(name, id) }
        s.hosts.map { it.group }.filter { it.isNotBlank() }.forEach { name ->
            m.getOrPut(name) { generateSequence(1) { it + 1 }.map { SyncCrypto.groupId(if (it == 1) name else "$name#$it") }.first(used::add) }
        }
        return m
    }

    override fun snapshot(): Pair<Map<String, JsonObject>, Set<String>> {
        val s = Vault.s; val out = LinkedHashMap<String, JsonObject>(); val present = HashSet<String>()
        // A secret we can't decrypt is left out, so sync keeps the last known value instead of clearing it on every device.
        fun JsonObjectBuilder.secret(k: String, account: String) { val v = Secrets.get(account); if (v != null || !Secrets.has(account)) str(k, v) }
        val gid = groupIds(s)
        s.groups.forEach { (id, name) -> out["group/$id"] = buildJsonObject { put("name", name) } }
        gid.forEach { (name, id) -> out["group/$id"] = buildJsonObject { put("name", name) } }
        s.hosts.forEach { h ->
            out["host/${id(h.id)}"] = buildJsonObject {
                put("label", h.label); put("hostname", h.hostname); put("port", h.port); put("username", h.username)
                str("groupId", gid[h.group]); str("keyId", id(h.keyId)); str("jumpHostId", id(h.jumpHostId)); str("startupSnippetId", id(h.startupSnippetId))
                secret("password", h.passwordAccount); str("identityId", id(h.identityId))
                // Only what was set, so a device that doesn't know them yet doesn't clear them.
                h.desktopPort?.let { put("desktopPort", it) }; h.desktopViewOnly?.let { put("desktopViewOnly", it) }; h.desktopQuality?.let { put("desktopQuality", it) }
            }
        }
        s.keys.forEach { k ->
            present += "key/${id(k.id)}"
            val pk = Secrets.get(k.secretAccount) ?: return@forEach
            out["key/${id(k.id)}"] = buildJsonObject {
                put("label", k.label); put("type", k.type); put("publicKey", k.publicKey); put("privateKey", pk); secret("passphrase", k.passphraseAccount)
            }
        }
        s.identities.forEach { i -> out["identity/${id(i.id)}"] = buildJsonObject { put("label", i.label); put("username", i.username); str("keyId", id(i.keyId)); secret("password", i.passwordAccount) } }
        s.snippets.forEach { n -> out["snippet/${id(n.id)}"] = buildJsonObject { put("name", n.name); put("script", n.script) } }
        s.forwards.forEach { f ->
            out["forward/${id(f.id)}"] = buildJsonObject {
                put("label", f.label); put("kind", "local"); str("hostId", id(f.hostId)); put("localPort", f.localPort)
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
        fun live(r: Rec) = !r.deleted && r.data != null && understands(r)
        // Secrets first, so nothing connects to a new host before its password is there.
        val secrets = HashMap<String, String?>()
        for (r in records) {
            val d = r.data.takeIf { live(r) }
            when (r.kind) {
                "host" -> { secrets["host-pw-${r.id}"] = d?.s("password"); if (r.deleted) secrets["host-vnc-${r.id}"] = null }
                "identity" -> secrets["id-pw-${r.id}"] = d?.s("password")
                "key" -> { secrets["key-${r.id}"] = d?.s("privateKey"); secrets["key-pp-${r.id}"] = d?.s("passphrase") }
            }
        }
        Secrets.setAll(secrets)
        Vault.update { s0 ->
            // Groups before hosts, so host.groupId resolves to a name. All renames at once, so two groups can swap names.
            val nameOf = groupIds(s0).entries.associate { (name, id) -> id to name }
            val groups = s0.groups.toMutableMap(); val renamed = HashMap<String, String>()
            for (r in records.filter { it.kind == "group" }) {
                val name = if (live(r)) r.data!!.s("name") ?: "" else null
                nameOf[r.id]?.let { old -> renamed[old] = name ?: "" }
                if (name != null) groups[r.id] = name else groups.remove(r.id)
            }
            var s = s0.copy(groups = groups, hosts = s0.hosts.map { h -> renamed[h.group]?.let { h.copy(group = it) } ?: h })
            for (r in records) {
                val d = r.data
                fun <T> List<T>.upsert(idOf: (T) -> String, item: T?): List<T> {   // keeps the item's place in the list
                    val at = indexOfFirst { idOf(it).lowercase() == r.id }
                    return if (item != null && at >= 0) mapIndexed { i, x -> if (i == at) item else x } else filter { idOf(it).lowercase() != r.id } + listOfNotNull(item)
                }
                s = when (r.kind) {
                    "host" -> s.copy(hosts = s.hosts.upsert({ it.id }, if (live(r)) {
                        val old = s.hosts.firstOrNull { it.id.lowercase() == r.id }
                        Host(id = r.id, label = d!!.s("label") ?: "", hostname = d.s("hostname") ?: "", port = d.i("port", 22), username = d.s("username") ?: "",
                            keyId = d.ref("keyId"), jumpHostId = d.ref("jumpHostId"), group = d.ref("groupId")?.let { groups[it] ?: nameOf[it] } ?: "",
                            startupSnippetId = d.ref("startupSnippetId"), lastConnected = old?.lastConnected, identityId = d.ref("identityId"),
                                desktopPort = d.num("desktopPort") ?: old?.desktopPort, desktopViewOnly = d.flag("desktopViewOnly") ?: old?.desktopViewOnly, desktopQuality = d.s("desktopQuality") ?: old?.desktopQuality)
                    } else null))
                    "key" -> s.copy(keys = s.keys.upsert({ it.id }, if (live(r)) SshKey(r.id, d!!.s("label") ?: "", d.s("type") ?: "", d.s("publicKey") ?: "") else null))
                    "identity" -> s.copy(identities = s.identities.upsert({ it.id }, if (live(r)) Identity(r.id, d!!.s("label") ?: "", d.s("username") ?: "", d.ref("keyId")) else null))
                    "snippet" -> s.copy(snippets = s.snippets.upsert({ it.id }, if (live(r)) Snippet(r.id, d!!.s("name") ?: "", d.s("script") ?: "") else null))
                    "forward" -> s.copy(forwards = s.forwards.upsert({ it.id }, if (live(r)) PortForward(r.id, d!!.s("label") ?: "", d.ref("hostId") ?: "",
                        d.i("localPort", 8080), d.s("destination") ?: "127.0.0.1", d.i("destinationPort", 80), d.b("enabled", true)) else null))
                    "known" -> s.copy(knownHosts = s.knownHosts.upsert({ it.host }, if (live(r)) {
                        val k = KnownHost(d!!.s("host") ?: r.id, d.s("keyType") ?: "", d.s("fingerprint") ?: "")
                        s.knownHosts.firstOrNull { it.host.lowercase() == r.id && it.fingerprint == k.fingerprint }?.let { k.copy(added = it.added) } ?: k
                    } else null))
                    "settings" -> if (live(r)) s.copy(settings = s.settings.copy(theme = d!!.s("theme") ?: s.settings.theme, fontSize = d.i("fontSize", s.settings.fontSize),
                        uiStyle = d.s("uiStyle") ?: s.settings.uiStyle, appearance = d.s("appearance") ?: s.settings.appearance)) else s
                    else -> s
                }
            }
            s
        }
    }

    /**
     * Puts back what this device had at its last sync ([ledger]) after vault.json or secrets.json was lost or unreadable.
     * Without this, sync would take the missing items for deletions and delete them on every device.
     * Secrets that can't be decrypted are always replaced. Returns how many items came back, not counting settings.
     */
    fun restore(ledger: List<Rec>, vaultLost: Boolean, secretsLost: Boolean): Int {
        val live = ledger.filter { !it.deleted && it.data != null && understands(it) }
        val lost = if (vaultLost) SyncMerge.lost(ledger, snapshot().second, ::understands) else emptyList()
        apply(lost)
        val have = Vault.s.let { s -> s.hosts.map { "host/${id(it.id)}" } + s.keys.map { "key/${id(it.id)}" } + s.identities.map { "identity/${id(it.id)}" } }.toSet()
        val fix = HashMap<String, String?>()
        fun check(account: String, value: String?) { if (value != null && (Secrets.unreadable(account) || secretsLost && !Secrets.has(account))) fix[account] = value }
        for (r in live) if (r.key in have) when (r.kind) {
            "host" -> check("host-pw-${r.id}", r.data!!.s("password"))
            "identity" -> check("id-pw-${r.id}", r.data!!.s("password"))
            "key" -> { check("key-${r.id}", r.data!!.s("privateKey")); check("key-pp-${r.id}", r.data.s("passphrase")) }
        }
        Secrets.setAll(fix)
        return lost.count { it.kind != "settings" }
    }
}
