package com.picad.netssh

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

fun newId() = UUID.randomUUID().toString()

@Serializable data class Host(
    val id: String = newId(), val label: String = "", val hostname: String = "", val port: Int = 22,
    val username: String = "", val keyId: String? = null, val jumpHostId: String? = null,
    val group: String = "", val startupSnippetId: String? = null, val lastConnected: Long? = null,
    val identityId: String? = null,   // a login shared by several hosts, made on an iPhone, iPad or Mac
    // Remote desktop, the same as on the iPhone. Null: never set, which is what the comment says.
    val desktopPort: Int? = null,          // on the server itself; null and 0: look for one
    val desktopViewOnly: Boolean? = null,  // null: yes
    val desktopQuality: String? = null,    // "Auto", "Low", "Medium" or "High"; null: Auto
) {
    val title get() = label.ifBlank { hostname }; val passwordAccount get() = "host-pw-$id"
    val desktopPortNumber get() = desktopPort?.takeIf { it in 1..65535 }
    /** The desktop's own login, see DesktopLogin. Only on this phone, not synced. */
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
    /** The text to send, with [values] in place of the {{name}}s. */
    fun filled(values: Map<String, String> = emptyMap()) = values.entries.fold(script.replace("\r\n", "\n")) { s, (k, v) -> s.replace("{{$k}}", v) } + "\n"
}
@Serializable data class KnownHost(val host: String, val type: String, val fingerprint: String, val added: Long = System.currentTimeMillis())
/** [kind]: "local", "remote" or "dynamic". [localPort] is the port that opens: on this phone, or for "remote" on the server. A "dynamic" rule has no destination. */
@Serializable data class PortForward(val id: String = newId(), val label: String, val hostId: String, val localPort: Int, val remoteHost: String, val remotePort: Int, val enabled: Boolean = true, val kind: String = "local")
@Serializable data class Settings(
    val theme: String = "Default", val fontSize: Int = 13, val biometricLock: Boolean = false,
    val blockScreenshots: Boolean = false,   // this device only, never synced
    val keepScreenOn: Boolean = true, val backspaceCtrlH: Boolean = false,
    val uiStyle: String = "iOS 27", val appearance: String = "System",
    val sendCrashReports: Boolean = true,   // anonymous crash reports, see CrashReporting.kt
)
@Serializable data class Snapshot(
    val hosts: List<Host> = emptyList(), val keys: List<SshKey> = emptyList(), val snippets: List<Snippet> = emptyList(),
    val knownHosts: List<KnownHost> = emptyList(), val forwards: List<PortForward> = emptyList(), val settings: Settings = Settings(),
    val deleted: List<String> = emptyList(),
    /** Sync v2: group id -> name, so a group made on iOS keeps its id here (hosts store the group by name). */
    val groups: Map<String, String> = emptyMap(),
    val identities: List<Identity> = emptyList(),
)

object Vault {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private lateinit var file: File
    val state = mutableStateOf(Snapshot())
    val s get() = state.value

    fun init(ctx: Context) {
        file = File(ctx.filesDir, "vault.json")
        if (file.exists()) runCatching { state.value = json.decodeFromString<Snapshot>(file.readText()) }
            // Unreadable: the app starts empty and the next change overwrites the file, so keep a copy (one per damaged file, named by its date).
            .onFailure { runCatching { file.copyTo(File(file.parentFile, "vault-unreadable-${file.lastModified()}.json")) } }
    }
    /** Called after every change (sync v2 uses it to schedule an automatic sync). */
    var onChange: (() -> Unit)? = null
    fun update(f: (Snapshot) -> Snapshot) {
        val before = state.value; val after = f(before)
        if (after == before) return
        state.value = after
        val tmp = File(file.parentFile, "vault.tmp"); tmp.writeText(json.encodeToString(Snapshot.serializer(), state.value)); tmp.renameTo(file)
        CrashReporting.rememberVaultStrings()
        onChange?.invoke()
    }
    fun upsertHost(h: Host) = update { s -> s.copy(hosts = if (s.hosts.any { it.id == h.id }) s.hosts.map { if (it.id == h.id) h else it } else s.hosts + h) }
    fun deleteHost(id: String) { Secrets.set("host-pw-$id", null); Secrets.set("host-vnc-$id", null); update { s -> s.copy(hosts = s.hosts.filter { it.id != id }, forwards = s.forwards.filter { it.hostId != id }, deleted = s.deleted + id) } }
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
