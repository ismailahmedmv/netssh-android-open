package com.picad.netssh.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.picad.netssh.*

private val PortForward.title get() = label.ifBlank { "Port $localPort" }

@Composable fun ForwardsPage(app: App) {
    val v by Vault.state.collectAsState()
    var editing by remember { mutableStateOf<PortForward?>(null) }; var deleting by remember { mutableStateOf<PortForward?>(null) }; var noHost by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize(), Arrangement.spacedBy(18.dp)) {
        PageTitle("Port Forwarding") { Btn("New Rule", kind = Kind.PRIMARY, icon = Icon.PLUS) {
            val h = v.hosts.firstOrNull(); if (h == null) noHost = true else editing = PortForward(label = "", hostId = h.id, localPort = 8080, remoteHost = "127.0.0.1", remotePort = 80)
        } }
        Hint("Local forwarding rules start automatically when you connect to the selected host. After a change, connect again.")
        if (v.forwards.isEmpty()) Empty("No rules yet", if (v.hosts.isEmpty()) "Add a host first. Each rule belongs to a host." else "A rule makes a port of a server, or of its network, reachable on this PC.")
        else ListCard(Modifier.weight(1f, false)) {
            itemsIndexed(v.forwards, { _, f -> f.id }) { i, f ->
                ListRow(f.title, "localhost:${f.localPort} → ${f.remoteHost}:${f.remotePort} via ${v.hosts.firstOrNull { it.id == f.hostId }?.title ?: "?"}", Icon.ARROWS, { editing = f },
                    listOf(MenuItem("Edit") { editing = f }, MenuItem("Delete", danger = true) { deleting = f }), i == v.forwards.lastIndex) {
                    Switch(f.enabled, "${f.title} is on") { on -> app.save { Vault.update { s -> s.copy(forwards = s.forwards.map { if (it.id == f.id) it.copy(enabled = on) else it }) } } }
                    Btn("Edit", height = 32.dp) { editing = f }; IconBtn(Icon.TRASH, "Delete ${f.title}") { deleting = f }
                }
            }
        }
    }
    editing?.let { f -> ForwardEditor(app, f, v) { editing = null } }
    if (noHost) Confirm("Add a host first", "A rule belongs to a host and starts when you connect to it. Add the host on the Hosts page, then make the rule.", onClose = { noHost = false })
    deleting?.let { f ->
        Confirm("Delete ${f.title}?", "This can't be undone.", "Delete", true, onClose = { deleting = null }) { app.save { Vault.update { s -> s.copy(forwards = s.forwards.filter { it.id != f.id }, deleted = s.deleted + f.id) } } }
    }
}

@Composable private fun ForwardEditor(app: App, f: PortForward, v: Snapshot, onClose: () -> Unit) {
    var label by remember { mutableStateOf(f.label) }; var host by remember { mutableStateOf(f.hostId) }; var local by remember { mutableStateOf("${f.localPort}") }
    var to by remember { mutableStateOf(f.remoteHost) }; var toPort by remember { mutableStateOf("${f.remotePort}") }; var tried by remember { mutableStateOf(false) }; val first = remember { FocusRequester() }
    fun port(s: String) = s.trim().toIntOrNull()?.takeIf { it in 1..65535 }
    fun String.orNull(bad: Boolean) = takeIf { tried && bad }
    val hostGone = v.hosts.none { it.id == host }; val badTo = to.isBlank() || to.trim().any { it.isWhitespace() }; val portText = "Enter a port from 1 to 65535."
    val twin = v.forwards.firstOrNull { it.id != f.id && it.enabled && it.localPort == port(local) }
    val ok = ok@{
        tried = true; val l = port(local); val r = port(toPort)
        if (l == null || r == null || hostGone || badTo) return@ok
        val n = f.copy(label = label.trim(), hostId = host, localPort = l, remoteHost = to.trim(), remotePort = r)
        if (app.save { Vault.update { s -> s.copy(forwards = if (s.forwards.any { it.id == n.id }) s.forwards.map { if (it.id == n.id) n.copy(enabled = it.enabled) else it } else s.forwards + n) } }) onClose()
    }
    Modal(if (v.forwards.any { it.id == f.id }) "Edit rule" else "New rule", onClose, 520.dp, ok, first, buttons = { Btn("Cancel", onClick = onClose); Btn("Save", kind = Kind.PRIMARY, onClick = ok) }) {
        Field(label, { label = it }, "Label", focus = first, onEnter = ok)
        Column { Picker(host, v.hosts.map { it.id to it.title }, "Host") { host = it }; "Choose a host.".orNull(hostGone)?.let { Problem(it, Modifier.padding(top = 5.dp)) } }
        Field(local, { local = it }, "Local port", problem = portText.orNull(port(local) == null), onEnter = ok)
        if (twin != null) Txt("${twin.title} uses port ${twin.localPort} too. If both run at once, only the first one works.",
            Modifier.fillMaxWidth().clip(R8).background(Ui.note).border(1.dp, Ui.noteEdge, R8).padding(horizontal = 12.dp, vertical = 9.dp), 13.sp, Ui.noteInk, lineHeight = 19.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Field(to, { to = it }, "Destination host", Modifier.weight(1f), problem = "Enter a host name or an IP address.".orNull(badTo), onEnter = ok)
            Field(toPort, { toPort = it }, "Destination port", Modifier.width(150.dp), problem = portText.orNull(port(toPort) == null), onEnter = ok)
        }
        Hint("The destination is seen from the host: 127.0.0.1 is the host itself.", size = 12.sp)
    }
}
