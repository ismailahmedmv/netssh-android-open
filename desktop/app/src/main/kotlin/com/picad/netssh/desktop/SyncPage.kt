package com.picad.netssh.desktop

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.picad.netssh.*
import com.picad.netssh.SyncCenter.Need
import kotlinx.coroutines.delay

/** What the Sync page and the card in the menu show. */
data class SyncState(val configured: Boolean = true, val connected: Boolean = false, val connecting: Boolean = false, val busy: Boolean = false, val need: Need = Need.NONE, val auto: Boolean = true,
    val paused: Boolean = false, val lastSync: Long? = null, val status: String = "", val problem: Boolean = false, val devices: List<SyncCenter.Device> = emptyList(), val now: Long = System.currentTimeMillis())
class SyncActions(val connect: () -> Unit = {}, val cancel: () -> Unit = {}, val disconnect: () -> Unit = {}, val submit: (String) -> Unit = {},
    val auto: (Boolean) -> Unit = {}, val sync: () -> Unit = {}, val forget: () -> Unit = {})

@Composable private fun syncState(): SyncState {
    // "2 min ago" must not stand still.
    val now by produceState(System.currentTimeMillis()) { while (true) { delay(30_000); value = System.currentTimeMillis() } }
    val c = SyncCenter; val provider by c.provider.collectAsState(); val google by c.googleConnected.collectAsState()
    return SyncState(GoogleDrive.configured, provider == "gdrive" && google, c.connecting.collectAsState().value,
        c.busy.collectAsState().value, c.need.collectAsState().value, c.auto.collectAsState().value,
        c.confirmDelete.collectAsState().value != null, c.lastSync.collectAsState().value, c.status.collectAsState().value, c.problem.collectAsState().value, c.devices.collectAsState().value, now)
}

@Composable fun SyncPage(app: App) = SyncView(syncState(), remember(app) {
    val c = SyncCenter
    SyncActions({ app.save { if (c.provider.value != "gdrive") c.setProvider("gdrive"); if (!c.googleConnected.value) c.connect() } }, c::cancelConnect, { app.save(c::disconnect) }, c::submitPassword,
        { app.save { c.setAuto(it) } }, c::syncNow, { app.save(c::forgetKey) })
})

@Composable internal fun SyncView(s: SyncState, act: SyncActions) = Box(Modifier.fillMaxSize()) {
    val scroll = rememberScrollState()
    Row(Modifier.fillMaxWidth().verticalScroll(scroll), Arrangement.spacedBy(24.dp)) {
        Column(Modifier.weight(1f, false).widthIn(max = 620.dp).fillMaxWidth(), Arrangement.spacedBy(16.dp)) {
            PageTitle("Sync")
            Txt("Keep hosts, keys, snippets, port forwards and settings the same on all your devices. Your vault is encrypted on this PC before it's stored in your own Google Drive.", color = Ui.body, lineHeight = 21.sp)
            DriveCard(s, act)
            if (s.connected && s.need != Need.NONE) key(s.need) { PasswordCard(s, act) }
            if (s.connected) SyncingCard(s, act)
        }
        Column(Modifier.width(300.dp).padding(top = 54.dp), Arrangement.spacedBy(12.dp)) {
            if (s.devices.isNotEmpty()) Devices(s)
            Column(Modifier.fillMaxWidth().clip(R12).background(Ui.note).border(1.dp, Ui.noteEdge, R12).padding(horizontal = 18.dp, vertical = 16.dp), Arrangement.spacedBy(4.dp)) {
                Txt("End-to-end encrypted", size = 13.sp, color = Ui.noteInk, weight = FontWeight.SemiBold, lineHeight = 19.5.sp)
                Txt("Google stores only scrambled data. Your hosts, keys and passwords are readable only on your devices.", size = 13.sp, color = Ui.noteInk, lineHeight = 19.5.sp)
            }
        }
    }
    if (scroll.canScrollForward || scroll.canScrollBackward) VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).offset(x = 18.dp).fillMaxHeight())
}

@Composable private fun Block(gap: Dp, content: @Composable ColumnScope.() -> Unit) = Card(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(horizontal = 20.dp, vertical = 18.dp), Arrangement.spacedBy(gap), content = content)
}

@Composable private fun DriveCard(s: SyncState, act: SyncActions) = Block(14.dp) {
    var asking by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        Box(Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)).background(if (s.connected) Color(0xFFE7F6EC) else Ui.chosen), Alignment.Center) {
            Glyph(if (s.connected) Icon.CHECK else Icon.CLOUD, 20.dp, if (s.connected) Color(0xFF15803D) else Ui.accent)
        }
        Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
            Txt(when { !s.configured -> "Google Drive isn't available in this version."; s.connected -> "Google Drive connected"; s.connecting -> "Finish signing in in your browser"; else -> "Google Drive" },
                size = 15.sp, weight = FontWeight.SemiBold)
            if (s.configured) Txt(if (s.connected) "Signed in with your Google account" else if (s.connecting) "This page changes by itself when you're done." else "Not connected", size = 13.sp, color = Ui.body)
        }
        if (s.connected) Btn("Disconnect", enabled = !s.busy, height = 34.dp) { asking = true }
        else if (s.connecting) Btn("Cancel", height = 34.dp, onClick = act.cancel)
    }
    if (!s.configured) return@Block
    if (!s.connected && !s.connecting) {
        if (s.status.isNotEmpty()) Status(s)
        Btn("Connect Google Drive", kind = Kind.PRIMARY, height = 38.dp, onClick = act.connect)
    }
    Hint("NET SSH only gets a hidden folder of its own in your Drive. It can't see your other files.", size = 12.sp)
    if (asking) Confirm("Disconnect Google Drive?", "Sync stops on this PC. Your data stays on this PC, and what is in your Google Drive stays there.", "Disconnect", true, onClose = { asking = false }, onOk = act.disconnect)
}

/** What core says about the last sync or sign-in, also when it failed. */
@Composable private fun Status(s: SyncState, modifier: Modifier = Modifier) = Txt(s.status, modifier, 13.sp, if (s.problem) Ui.danger else Ui.soft, lineHeight = 19.5.sp)

@Composable private fun PasswordCard(s: SyncState, act: SyncActions) = Block(12.dp) {
    val create = s.need == Need.CREATE
    var pw by remember { mutableStateOf("") }; var again by remember { mutableStateOf("") }; var problem by remember { mutableStateOf<String?>(null) }; var other by remember { mutableStateOf<String?>(null) }
    var sent by remember { mutableStateOf(false) }; val second = remember { FocusRequester() }
    // Taken as typed, spaces too: the other devices do the same.
    fun submit() {
        problem = if (create && pw.length < 8) "Use at least 8 characters." else if (pw.isEmpty()) "Enter the sync password." else null
        other = if (create && problem == null && again != pw) "The passwords don't match." else null
        if (!s.busy && problem == null && other == null) { sent = true; act.submit(pw) }
    }
    // Still asking after an answer was sent: the status says why.
    val refused = s.status.takeIf { sent && !s.busy && it.isNotEmpty() }
    Txt(if (create) "Create a sync password" else "Enter sync password", Modifier.semantics { heading() }, 15.sp, weight = FontWeight.SemiBold)
    Hint((if (create) "This is the first device. The sync password encrypts your vault. You'll enter it once on each new device. It can't be recovered."
        else "Enter the sync password you set on your other device.") + " It stays on this PC, encrypted with your Windows account.")
    if (create) {
        Field(pw, { pw = it; problem = null; sent = false }, "Sync password (at least 8 characters)", password = true, problem = problem, enabled = !s.busy,
            onEnter = { if (again.isEmpty() && pw.length >= 8) second.requestFocus() else submit() })
        Field(again, { again = it; other = null; sent = false }, "Repeat the password", password = true, problem = other ?: refused, enabled = !s.busy, focus = second, onEnter = ::submit)
        Btn(if (s.busy) "Syncing…" else "Create and sync", kind = Kind.PRIMARY, enabled = !s.busy, height = 38.dp, onClick = ::submit)
    } else Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(10.dp)) {
        Field(pw, { pw = it; problem = null; sent = false }, null, Modifier.weight(1f), "Sync password", password = true, problem = problem ?: refused, enabled = !s.busy, onEnter = ::submit)
        Btn(if (s.busy) "Syncing…" else "Unlock and sync", kind = Kind.PRIMARY, enabled = !s.busy, height = 38.dp, onClick = ::submit)
    }
    if (!sent && s.status.isNotEmpty()) Status(s)
}

@Composable private fun SyncingCard(s: SyncState, act: SyncActions) = Card(Modifier.fillMaxWidth()) {
    var asking by remember { mutableStateOf(false) }; val ready = !s.busy && s.need == Need.NONE
    Column(Modifier.padding(horizontal = 20.dp, vertical = 6.dp)) {
        SwitchRow("Sync automatically", s.auto, set = act.auto)
        Rule()
        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Txt("Last synced", Modifier.weight(1f)); Txt(s.lastSync?.let { ago(it, s.now) } ?: "Not synced yet", size = 13.sp, color = Ui.body)
        }
        Rule()
        // The text of the two buttons lines up with the rows above.
        Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            TextBtn(if (s.busy) "Syncing…" else "Sync now", Modifier.offset(x = (-4).dp), enabled = ready, onClick = act.sync); Spacer(Modifier.weight(1f))
            TextBtn("Forget sync password on this PC", Modifier.offset(x = 4.dp), Ui.danger, 13.sp, FontWeight.Normal, ready) { asking = true }
        }
        if (s.need == Need.NONE && s.status.isNotEmpty()) { Rule(); Status(s, Modifier.padding(vertical = 12.dp)) }
    }
    if (asking) Confirm("Forget the sync password?", "Sync stops on this PC until you enter it again. Nothing is deleted.", "Forget", true, onClose = { asking = false }, onOk = act.forget)
}

@Composable private fun Devices(s: SyncState) = Card(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(horizontal = 18.dp, vertical = 16.dp)) {
        SectionTitle("Your devices", Modifier.padding(bottom = 10.dp))
        s.devices.sortedByDescending { it.thisDevice }.forEach { d ->
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(if (s.now - d.lastWritten < 3_600_000) Ui.good else Ui.idle))
                Txt(if (d.thisDevice) "This PC (Windows)" else shown(d.name), Modifier.weight(1f), lines = 1); Txt(ago(d.lastWritten, s.now), size = 12.sp, color = Ui.muted, lines = 1)
            }
        }
    }
}

/** Over the whole window while a sync waits because it would delete most of the vault. It stays until one of the two is picked; Enter and Esc do nothing, as it can open while someone types. */
@Composable fun SyncDeleteQuestion() {
    val (n, total) = SyncCenter.confirmDelete.collectAsState().value ?: return
    SyncDeleteQuestion(n, total, SyncCenter::keepVault, SyncCenter::confirmDeletes)
}

@Composable internal fun SyncDeleteQuestion(n: Int, total: Int, keep: () -> Unit, delete: () -> Unit) = Modal("This sync would delete $n of your $total items", {}, 420.dp, buttons = {
    Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
        Btn("Keep my vault", Modifier.fillMaxWidth(), Kind.PRIMARY, height = 44.dp, onClick = keep)
        Btn("Delete them everywhere", Modifier.fillMaxWidth(), Kind.DANGER_LINE, height = 44.dp, onClick = delete)
    }
}) { Hint("They would be deleted on all your devices. This usually means this device lost its data, not that you deleted them.") }

/** The small card at the bottom of the menu. */
@Composable fun SyncCard(open: () -> Unit) = SyncCardView(syncState(), open)

@Composable internal fun SyncCardView(s: SyncState, open: () -> Unit) {
    if (!s.connected) return
    val on = source(); val hover by on.collectIsHoveredAsState(); val shape = RoundedCornerShape(10.dp)
    val title = when {
        s.busy -> "Syncing…"; s.need == Need.ENTER -> "Enter sync password"; s.need == Need.CREATE -> "Create sync password"; s.paused -> "Sync paused"
        s.lastSync == null -> "Not synced yet"; else -> "Synced " + ago(s.lastSync, s.now).let { if (it == "now") "just now" else it }
    }
    Column(Modifier.fillMaxWidth().clip(shape).background(if (hover) Ui.hover else Ui.card).border(1.dp, Ui.line, shape).ring(on, shape).clickable(on, null, role = Role.Button, onClick = open)
        .padding(horizontal = 12.dp, vertical = 13.dp), Arrangement.spacedBy(3.dp)) {
        Txt(title, size = 12.sp, weight = FontWeight.SemiBold, lines = 1)
        Txt("Google Drive" + if (s.devices.isEmpty()) "" else if (s.devices.size == 1) " · 1 device" else " · ${s.devices.size} devices", size = 12.sp, color = Ui.body, lines = 1)
    }
}
