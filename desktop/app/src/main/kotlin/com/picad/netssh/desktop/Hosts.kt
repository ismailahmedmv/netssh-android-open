package com.picad.netssh.desktop

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.picad.netssh.*

/** The names in use by hosts and those that sync knows, sorted. */
internal val Snapshot.groupNames get() = (hosts.map { it.group } + groups.values).filter { it.isNotBlank() }.distinct().sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it })

@Composable fun HostsPage(app: App) = Column(Modifier.fillMaxSize()) {
    val v = Vault.state.collectAsState().value; val synced by SyncCenter.lastSync.collectAsState()
    var query by remember { mutableStateOf("") }; var quick by remember { mutableStateOf(false) }; var deleting by remember { mutableStateOf<Host?>(null) }
    val names = v.groupNames
    // "" is Ungrouped, null is no choice. A group that sync removed meanwhile is no choice either.
    var chosen by remember { mutableStateOf<String?>(null) }; val group = chosen?.takeIf { names.isNotEmpty() && (it.isEmpty() || it in names) }
    val q = query.trim(); val grid = names.isNotEmpty() && q.isEmpty()
    val shown = v.hosts.filter { h -> (group == null || h.group.ifBlank { "" } == group) && (q.isEmpty() || listOf(h.label, h.hostname, h.username, h.group).any { it.contains(q, true) }) }
    // A password can change without a change of the vault, so look again after everything that may do that.
    val passwords = remember(v, synced, app.editing, quick) { v.hosts.filter { Secrets.has(it.passwordAccount) }.map { it.id }.toSet() }

    // One host is always selected, the first one until the user picks another.
    var picked by remember { mutableStateOf<String?>(null) }; val on = shown.firstOrNull { it.id == picked } ?: shown.firstOrNull()
    var menu by remember { mutableStateOf<Pair<String, IntOffset?>?>(null) }
    val state = rememberLazyListState(); val list = remember { FocusRequester() }; val s = source(); val focused by s.collectIsFocusedAsState()
    val search = remember { FocusRequester() }
    LaunchedEffect(app.findHosts) { if (app.findHosts > 0) { search.requestFocus(); app.findHosts = 0 } }   // back to 0, or the page would take the keyboard each time it opens
    LaunchedEffect(q) { state.scrollToItem(0) }
    // The host to scroll to once it is in the list.
    var reveal by remember { mutableStateOf<String?>(null) }; val above = (if (grid) 1 + (names.size + 4) / 4 else 0) + 1
    LaunchedEffect(reveal, shown) { shown.indexOfFirst { it.id == reveal }.let { if (it >= 0) { state.reveal(above + it); reveal = null } } }
    fun pick(h: Host) { picked = h.id; reveal = h.id }

    fun duplicate(h: Host) {
        val copy = h.copy(id = newId(), label = "${h.title} copy", lastConnected = null)
        if (app.save { Secrets.setAll(mapOf(copy.passwordAccount to Secrets.get(h.passwordAccount), copy.desktopAccount to Secrets.get(h.desktopAccount))); Vault.upsertHost(copy) }) pick(copy)
    }
    fun delete(h: Host) {
        val at = shown.indexOfFirst { it.id == h.id }; val next = shown.getOrNull(at + 1) ?: shown.getOrNull(at - 1)
        if (app.save { Vault.deleteHost(h.id) } && picked == h.id) picked = next?.id
    }
    fun actions(h: Host) = listOf(MenuItem("Connect") { app.connect(h) }, MenuItem("Desktop") { app.openDesktop(h) }, MenuItem("SFTP") { app.connect(h, Side.SFTP) }, MenuItem("Edit") { app.editing = h }, MenuItem("Duplicate") { duplicate(h) },
        MenuItem("Add SSH key to server") { app.installing = h to null }, MenuItem("Delete", danger = true) { deleting = h })
    fun key(e: KeyEvent): Boolean {
        if (!focused || on == null || e.type != KeyEventType.KeyDown) return false   // a button inside the list has its own keys
        val at = shown.indexOf(on)
        when {
            e.key == Key.DirectionDown -> pick(shown.getOrElse(at + 1) { on }); e.key == Key.DirectionUp -> pick(shown.getOrElse(at - 1) { on })
            e.key == Key.Enter || e.key == Key.NumPadEnter -> app.connect(on)
            e.key == Key.F2 -> app.editing = on
            e.key == Key.Delete -> deleting = on
            e.key == Key.Menu || e.key == Key.F10 && e.isShiftPressed -> { pick(on); menu = on.id to null }
            else -> return false
        }
        return true
    }

    PageTitle("Hosts") {
        Field(query, { query = it }, null, Modifier.width(270.dp), "Search hosts (Ctrl+F)", focus = search, icon = Icon.SEARCH, height = 36.dp) { if (on != null) list.requestFocus() }
        Btn("Quick Connect") { quick = true }
        Btn("New Host", kind = Kind.PRIMARY, icon = Icon.PLUS) { app.editing = Host(group = group ?: "") }
    }
    Spacer(Modifier.height(18.dp))
    Box(Modifier.weight(1f, false)) {
        LazyColumn(Modifier.fillMaxWidth().focusRequester(list).onKeyEvent(::key).focusable(shown.isNotEmpty(), s), state) {
            if (grid) {
                item("groups") { SectionTitle("Groups", Modifier.padding(bottom = 18.dp).semantics { heading() }) }
                val rows = (names + "").chunked(4)
                itemsIndexed(rows) { i, row ->
                    Row(Modifier.padding(bottom = if (i == rows.lastIndex) 15.dp else 12.dp), Arrangement.spacedBy(12.dp)) {
                        row.forEach { g -> GroupCard(g.ifEmpty { "Ungrouped" }, v.hosts.count { it.group.ifBlank { "" } == g }, group == g, Modifier.weight(1f)) { chosen = if (group == g) null else g } }
                        repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
            item("heading") {
                Row(Modifier.fillMaxWidth().height(21.dp + 15.dp).padding(bottom = 15.dp), verticalAlignment = Alignment.CenterVertically) {
                    SectionTitle(if (group == null) "All hosts" else group.ifEmpty { "Ungrouped" }, Modifier.weight(1f).semantics { heading() })
                    if (group != null) TextBtn("Show all", Modifier.offset(x = 4.dp), size = 13.sp) { chosen = null }
                }
            }
            itemsIndexed(shown, { _, h -> h.id }) { i, h ->
                val login = v.keys.firstOrNull { it.id == h.keyId }?.let { "Key: ${it.label}" } ?: if (h.id in passwords) "Password" else v.identities.firstOrNull { it.id == h.identityId }?.let { "Identity: ${it.label.ifBlank { it.username }}" } ?: "No login set"
                HostRow(h, login, h == on, focused, i == 0, i == shown.lastIndex,
                    { picked = h.id; list.requestFocus() }, { app.connect(h) }, { picked = h.id; list.requestFocus(); menu = h.id to it }) { menu?.takeIf { it.first == h.id }?.let { Menu(actions(h), it.second) { menu = null } } }
            }
            if (shown.isEmpty()) item("empty") {
                if (v.hosts.isEmpty()) Empty("No hosts yet", "Click New Host to save your first server, or Quick Connect to open one by its address.")
                else Txt(if (q.isEmpty()) "No hosts in this group." else "No host matches \"$q\".", size = 13.sp, color = Ui.muted)
            }
        }
        if (state.canScrollForward || state.canScrollBackward) VerticalScrollbar(rememberScrollbarAdapter(state), Modifier.matchParentSize().wrapContentWidth(Alignment.End).offset(x = 16.dp))
    }
    if (shown.isNotEmpty()) Txt("Double-click a host to connect · Right-click for Desktop, Edit, Duplicate, SFTP, Add SSH key to server", Modifier.padding(top = 18.dp), 12.sp, Ui.muted, lines = 1)

    if (quick) QuickConnect(app) { quick = false }
    deleting?.let { h -> Confirm("Delete ${h.title}?", "Its saved password and its port forwards are deleted too.", "Delete", true, onClose = { deleting = null }) { delete(h) } }
}

/** Scrolls only as far as needed to show the whole row [i]. */
private suspend fun LazyListState.reveal(i: Int) {
    val row = layoutInfo.visibleItemsInfo.firstOrNull { it.index == i } ?: return scrollToItem(i)
    if (row.offset < layoutInfo.viewportStartOffset) scrollToItem(i) else (row.offset + row.size - layoutInfo.viewportEndOffset).let { if (it > 0) scrollBy(it.toFloat()) }
}

@Composable private fun GroupCard(name: String, hosts: Int, on: Boolean, modifier: Modifier, pick: () -> Unit) {
    val s = source(); val hover by s.collectIsHoveredAsState()
    Row(modifier.clip(R12).background(if (on) Ui.chosen else if (hover) Ui.hover else Ui.card).border(1.dp, if (on) Ui.accent else Ui.line, R12).ring(s, R12).selectable(on, s, null, role = Role.Button, onClick = pick)
        .padding(horizontal = 16.dp, vertical = 14.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        Box(Modifier.size(34.dp).clip(R8).background(if (on) Ui.card else Ui.chosen), Alignment.Center) { Glyph(Icon.FOLDER, 16.dp, Ui.accent) }
        Column { Txt(name, weight = FontWeight.SemiBold, lines = 1); Txt(if (hosts == 1) "1 host" else "$hosts hosts", size = 12.sp, color = Ui.muted, lines = 1) }
    }
}

/** The speed set in Windows. Compose's own double-click takes only 40 to 300 ms. */
private val doubleClickMs by lazy { (java.awt.Toolkit.getDefaultToolkit().getDesktopProperty("awt.multiClickInterval") as? Int ?: 500).toLong() }

/** The list scrolls with the groups above it, so each row draws its own part of the white box. */
@Composable private fun HostRow(h: Host, login: String, on: Boolean, focused: Boolean, first: Boolean, last: Boolean, pick: () -> Unit, connect: () -> Unit, rightClick: (IntOffset) -> Unit, menu: @Composable () -> Unit) {
    val s = source(); val hover by s.collectIsHoveredAsState()
    fun shape(r: Dp) = RoundedCornerShape(if (first) r else 0.dp, if (first) r else 0.dp, if (last) r else 0.dp, if (last) r else 0.dp)
    Box(Modifier.background(Ui.line, shape(12.dp)).padding(start = 1.dp, end = 1.dp, top = if (first) 1.dp else 0.dp, bottom = if (last) 1.dp else 0.dp)) {
        Column(Modifier.clip(shape(11.dp)).background(if (on) (if (focused) Ui.chosen else Ui.hover) else if (hover) Ui.page else Ui.card).hoverable(s)
            .pointerInput(h) {
                var before = -1_000_000L
                awaitEachGesture { val now = awaitFirstDown().uptimeMillis; pick(); if (now - before <= doubleClickMs) { before = -1_000_000L; connect() } else before = now }
            }.onRightClick(rightClick).semantics(true) { selected = on }) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
                Box(Modifier.size(36.dp).clip(RoundedCornerShape(9.dp)).background(Ui.ink), Alignment.Center) { Txt(">_", size = 13.sp, color = Color(0xFF7EE2A8), mono = true) }
                Column(Modifier.weight(1f)) { Txt(h.title, weight = FontWeight.SemiBold, lines = 1); Txt(h.address, size = 12.sp, color = Ui.muted, mono = true, lines = 1) }
                Txt(h.group, Modifier.width(120.dp), 12.sp, Ui.body, lines = 1); Txt(login, Modifier.width(110.dp), 12.sp, Ui.body, lines = 1)
                // Not a stop for the Tab key: Enter in the list does the same, and there may be hundreds.
                Btn("Connect", Modifier.focusProperties { canFocus = false }.semantics { contentDescription = "Connect to ${h.title}" }, height = 32.dp, onClick = connect)
            }
            if (!last) Rule()
        }
        menu()
    }
}
