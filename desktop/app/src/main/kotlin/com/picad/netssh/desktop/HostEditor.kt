package com.picad.netssh.desktop

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.picad.netssh.*

/** What someone typed as an address. [user] is empty and [port] null when it has none. [problem]: it isn't an address, and why. */
internal data class Address(val user: String = "", val host: String = "", val port: Int? = null, val problem: String? = null)

/** Reads "user@host:port", "ssh://user@host:port/", "ssh user@host -p 2222" and IPv6 addresses, which need brackets when a port follows. */
internal fun parseAddress(text: String): Address {
    val bad = Address(problem = "Enter an address such as admin@203.0.113.10 or admin@example.com:2222.")
    val words = text.trim().split(Regex("\\s+")).toMutableList(); var port: String? = null
    if (words.size > 1 && words[0].equals("ssh", true)) words.removeAt(0)
    val p = words.indexOfFirst { it.startsWith("-p") }
    if (p >= 0) port = words.removeAt(p).drop(2).ifEmpty { if (p < words.size) words.removeAt(p) else "" }
    var host = words.singleOrNull() ?: return bad
    if (host.startsWith("ssh://", true)) host = host.drop(6).substringBefore('/')
    val user = host.substringBeforeLast('@', "").substringBefore(':'); host = host.substringAfterLast('@')   // "user:password@host" must not show a password in the list
    if (host.startsWith('[')) {
        val after = host.substringAfter(']', "?"); host = host.drop(1).substringBefore(']')
        if (after.startsWith(':')) port = port ?: after.drop(1) else if (after.isNotEmpty()) return bad
    } else if (host.count { it == ':' } == 1) { port = port ?: host.substringAfter(':'); host = host.substringBefore(':') }
    if (!validHost(host)) return bad
    val n = port?.toIntOrNull()?.takeIf { it in 1..65535 }
    return if (port != null && n == null) Address(problem = "The port must be a number from 1 to 65535.") else Address(user, host, n)
}

/** A name, an IPv4 address or an IPv6 address without brackets. */
internal fun validHost(h: String) = if (':' in h) h.count { it == ':' } > 1 && Regex("[0-9A-Fa-f:.]+(%[A-Za-z0-9._-]+)?").matches(h)
    else h.isNotEmpty() && h[0] != '-' && h.all { it.isLetterOrDigit() || it in ".-_" }

private const val KEPT = "Saved on this PC, encrypted with your Windows account."
internal const val UNREADABLE = "This Windows account can't read the saved password. Type it again."

/** Adds [host] to the vault, or changes it when the vault has a host with its id. */
@Composable fun HostEditor(app: App, host: Host, onClose: () -> Unit) {
    val v = Vault.state.collectAsState().value; val new = remember { Vault.host(host.id) == null }
    var label by remember { mutableStateOf(host.label) }; var hostname by remember { mutableStateOf(host.hostname) }; var port by remember { mutableStateOf("${host.port}") }
    var user by remember { mutableStateOf(host.username) }; var group by remember { mutableStateOf(host.group) }
    val before = remember { Secrets.get(host.passwordAccount) ?: "" }; var password by remember { mutableStateOf(before) }; val unreadable = remember { Secrets.unreadable(host.passwordAccount) }
    // What no longer exists shows as None, and is saved as none.
    var keyId by remember { mutableStateOf(host.keyId) }; val key = keyId.takeIf { id -> v.keys.any { it.id == id } }
    var jumpId by remember { mutableStateOf(host.jumpHostId) }; val jumps = v.hosts.filter { it.id != host.id }; val jump = jumpId.takeIf { id -> jumps.any { it.id == id } }
    var snippetId by remember { mutableStateOf(host.startupSnippetId) }; val snippet = snippetId.takeIf { id -> v.snippets.any { it.id == id } }
    var badHost by remember { mutableStateOf<String?>(null) }; var badPort by remember { mutableStateOf<String?>(null) }
    var picking by remember { mutableStateOf(false) }; val first = remember { FocusRequester() }

    /** A full address in the hostname field goes to the fields it belongs in. */
    fun split() { val a = parseAddress(hostname); if (a.problem == null) { hostname = a.host; if (a.user.isNotEmpty()) user = a.user; a.port?.let { port = "$it" } } }
    fun save() {
        split(); val p = port.trim().toIntOrNull()?.takeIf { it in 1..65535 }
        badHost = if (validHost(hostname.trim())) null else "Enter a valid hostname or IP address."; badPort = if (p != null) null else "From 1 to 65535."
        if (badHost != null || p == null) return
        // Unchanged stays untouched, also a password that can't be read here. The rest starts from the host as it is now: sync may have changed it.
        if (app.save {
            if (password != before) Secrets.set(host.passwordAccount, password)
            Vault.upsertHost((Vault.host(host.id) ?: host).copy(label = label.trim(), hostname = hostname.trim(), port = p, username = user.trim(), group = group.trim(), keyId = key, jumpHostId = jump, startupSnippetId = snippet))
        }) onClose()
    }

    Modal(if (new) "New Host" else "Edit Host", onClose, 600.dp, ::save, first, buttons = { Btn("Cancel", onClick = onClose); Btn("Save", kind = Kind.PRIMARY, onClick = ::save) }) {
        Field(label, { label = it }, "Label", placeholder = "Optional", focus = first, onEnter = ::save)
        Two {
            Field(hostname, { hostname = it; badHost = null }, "Hostname or IP", Modifier.weight(1f).onFocusChanged { if (!it.hasFocus) split() }, problem = badHost, onEnter = ::save)
            Field(port, { port = it; badPort = null }, "Port", Modifier.width(120.dp), problem = badPort, onEnter = ::save)
        }
        Vault.identity(host.identityId)?.let { Hint("Uses the identity \"${it.label.ifBlank { it.username }}\" from your Apple device for what you leave empty here.", size = 12.sp) }
        Two { m ->
            Field(user, { user = it }, "Username", m, onEnter = ::save)
            Column(m) {
                Field(password, { password = it }, "Password", password = true, onEnter = ::save)
                if (unreadable && password.isEmpty()) Problem(UNREADABLE, Modifier.padding(top = 5.dp)) else Hint(KEPT, Modifier.padding(top = 5.dp), 12.sp)
            }
        }
        Two { m ->
            Picker(key, listOf(null to "None") + v.keys.map { it.id to "${it.label} (${keyType(it.type)})" }, "SSH key", m) { keyId = it }
            Picker(jump, listOf(null to "None") + jumps.map { it.id to it.title }, "Jump host", m) { jumpId = it }
        }
        Two { m ->
            Box(m) {
                Field(group, { group = it }, "Group", onEnter = ::save)
                if (v.groupNames.isNotEmpty()) IconBtn(Icon.CHEVRON, "Choose a group", Modifier.align(Alignment.BottomEnd).padding(3.dp), glyph = 14.dp, color = Ui.muted) { picking = true }
                if (picking) Menu(v.groupNames.map { MenuItem(it, checked = it == group.trim()) { group = it } }) { picking = false }
            }
            Picker(snippet, listOf(null to "None") + v.snippets.map { it.id to it.name }, "Startup snippet", m) { snippetId = it }
        }
    }
}

/** Two fields side by side. */
@Composable private fun Two(content: @Composable RowScope.(Modifier) -> Unit) = Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(16.dp)) { content(Modifier.weight(1f)) }

/** Connects to a typed address. A new one is saved to the vault first, as on the iPhone. */
@Composable fun QuickConnect(app: App, onClose: () -> Unit) {
    var text by remember { mutableStateOf("") }; var password by remember { mutableStateOf("") }; var problem by remember { mutableStateOf<String?>(null) }; val first = remember { FocusRequester() }
    /** Without a typed username, a saved host is only used when there is no doubt which one. */
    fun saved(a: Address): Host? {
        val same = Vault.s.hosts.filter { it.hostname.equals(a.host, true) && it.port == (a.port ?: 22) }
        return if (a.user.isEmpty()) same.singleOrNull()?.takeIf { it.username.isNotBlank() } else same.firstOrNull { it.username == a.user }
    }
    fun go() {
        val a = parseAddress(text); if (a.problem != null) { problem = a.problem; return }
        val port = a.port ?: 22; val saved = saved(a)
        if (saved == null && a.user.isEmpty()) { problem = "Add your username in front, such as admin@${a.host}."; return }
        val h = saved ?: Host(label = a.host, hostname = a.host, port = port, username = a.user)
        if (app.save { if (password.isNotEmpty()) Secrets.set(h.passwordAccount, password); if (saved == null) Vault.upsertHost(h) }) { onClose(); app.connect(h) }
    }
    Modal("Quick Connect", onClose, onEnter = ::go, focus = first, buttons = { Btn("Cancel", onClick = onClose); Btn("Connect", kind = Kind.PRIMARY, onClick = ::go) }) {
        Field(text, { text = it; problem = null }, "Address", placeholder = "user@host:port", problem = problem, focus = first, onEnter = ::go)
        Field(password, { password = it }, "Password (optional)", password = true, onEnter = ::go)
        val replaces = if (password.isEmpty()) null else parseAddress(text).takeIf { it.problem == null }?.let(::saved)?.takeIf { Secrets.has(it.passwordAccount) }
        Hint(if (replaces != null) "${replaces.title} is in your vault. This password replaces the one saved for it." else "A new host is saved in your vault with this password, then connected.", size = 12.sp)
    }
}
