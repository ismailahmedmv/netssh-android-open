package com.picad.netssh

// The saved data. Same fields and JSON as Model.kt in the Android app, so keep the two in step.
// New fields must have a default, or old vaults stop loading.

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.util.UUID

fun newId() = UUID.randomUUID().toString()

@Serializable data class Host(
    val id: String = newId(), val label: String = "", val hostname: String = "", val port: Int = 22,
    val username: String = "", val keyId: String? = null, val jumpHostId: String? = null,
    val group: String = "", val startupSnippetId: String? = null, val lastConnected: Long? = null,
    val identityId: String? = null,   // a login shared by several hosts, made on an iPhone, iPad or Mac
    val desktopPort: Int? = null, val desktopViewOnly: Boolean? = null, val desktopQuality: String? = null,   // remote desktop, see Model.kt in the Android app. Null: never set
) {
    val title get() = label.ifBlank { hostname }; val passwordAccount get() = "host-pw-$id"
    val desktopPortNumber get() = desktopPort?.takeIf { it in 1..65535 }
    /** The desktop's own login, see DesktopLogin. Only on this PC, not synced. */
    val desktopAccount get() = "host-vnc-$id"
}

@Serializable data class SshKey(val id: String = newId(), val label: String, val type: String, val publicKey: String) {
    val secretAccount get() = "key-$id"; val passphraseAccount get() = "key-pp-$id"
}
/** A username with a key or password that several hosts use. Only the iPhone, iPad and Mac app can edit these. */
@Serializable data class Identity(val id: String, val label: String = "", val username: String = "", val keyId: String? = null) { val passwordAccount get() = "id-pw-$id" }
@Serializable data class Snippet(val id: String = newId(), val name: String, val script: String) {
    /** The names in {{name}}: values to ask for before it runs. */
    val variables get() = Regex("\\{\\{([A-Za-z0-9_]+)\\}\\}").findAll(script).map { it.groupValues[1] }.distinct().toList()
}
@Serializable data class KnownHost(val host: String, val type: String, val fingerprint: String, val added: Long = System.currentTimeMillis())
@Serializable data class PortForward(val id: String = newId(), val label: String, val hostId: String, val localPort: Int, val remoteHost: String, val remotePort: Int, val enabled: Boolean = true)
@Serializable data class Settings(
    val theme: String = "Default", val fontSize: Int = 13, val biometricLock: Boolean = false,
    val keepScreenOn: Boolean = true, val backspaceCtrlH: Boolean = false,
    val uiStyle: String = "iOS 27", val appearance: String = "System",
)
@Serializable data class Snapshot(
    val hosts: List<Host> = emptyList(), val keys: List<SshKey> = emptyList(), val snippets: List<Snippet> = emptyList(),
    val knownHosts: List<KnownHost> = emptyList(), val forwards: List<PortForward> = emptyList(), val settings: Settings = Settings(),
    val deleted: List<String> = emptyList(),
    /** Sync v2: group id -> name, so a group made on iOS keeps its id here (hosts store the group by name). */
    val groups: Map<String, String> = emptyMap(),
    val identities: List<Identity> = emptyList(),
)

/** The vault: one JSON file. Change it only through [update], from any thread. Passwords and private keys are in [Secrets]. */
object Vault {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private lateinit var file: File
    private val flow = MutableStateFlow(Snapshot())
    val state: StateFlow<Snapshot> = flow.asStateFlow()
    val s get() = flow.value

    /** Called after every change (sync uses it to schedule an automatic sync). */
    @Volatile var onChange: (() -> Unit)? = null

    /** Loads [dir]/vault.json. A file that can't be read is kept as vault-unreadable-<time>.json, never overwritten. */
    fun init(dir: File) {
        dir.mkdirs(); file = File(dir, "vault.json")
        flow.value = if (!file.exists()) Snapshot() else runCatching { json.decodeFromString<Snapshot>(file.readText()) }.getOrElse {
            Files.copy(file.toPath(), File(dir, "vault-unreadable-${System.currentTimeMillis()}.json").toPath()); Snapshot()
        }
    }

    fun update(f: (Snapshot) -> Snapshot) {
        val changed = synchronized(this) {
            val before = flow.value; val after = f(before)
            if (after == before) return@synchronized false
            writeAtomic(file, json.encodeToString(Snapshot.serializer(), after))
            flow.value = after; true
        }
        if (changed) onChange?.invoke()
    }

    fun upsertHost(h: Host) = update { s -> s.copy(hosts = if (s.hosts.any { it.id == h.id }) s.hosts.map { if (it.id == h.id) h else it } else s.hosts + h) }
    fun deleteHost(id: String) {
        Secrets.setAll(mapOf("host-pw-$id" to null, "host-vnc-$id" to null))
        update { s -> s.copy(hosts = s.hosts.filter { it.id != id }, forwards = s.forwards.filter { it.hostId != id }, deleted = s.deleted + id) }
    }
    fun host(id: String?) = s.hosts.firstOrNull { it.id == id }
    fun key(id: String?) = s.keys.firstOrNull { it.id == id }
    fun identity(id: String?) = s.identities.firstOrNull { it.id == id }
}

data class Theme(val name: String, val bg: Int, val fg: Int, val cursor: Int, val light: Boolean = false)
val Themes = listOf(
    Theme("Default", 0xFF191F36.toInt(), 0xFF21CC85.toInt(), 0xFF21CC85.toInt()),
    Theme("Classic", 0xFF101317.toInt(), 0xFFE6E6E6.toInt(), 0xFFE6E6E6.toInt()),
    Theme("Dracula", 0xFF282A36.toInt(), 0xFFF8F8F2.toInt(), 0xFFBD93F9.toInt()),
    Theme("Solarized Dark", 0xFF002B36.toInt(), 0xFF93A1A1.toInt(), 0xFF93A1A1.toInt()),
    Theme("Hacker", 0xFF000000.toInt(), 0xFF00FF66.toInt(), 0xFF00FF66.toInt()),
    Theme("Light", 0xFFFAFAFA.toInt(), 0xFF202020.toInt(), 0xFF202020.toInt(), light = true),
)
fun themeNamed(n: String) = Themes.firstOrNull { it.name == n } ?: Themes[0]
