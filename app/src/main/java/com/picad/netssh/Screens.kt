package com.picad.netssh

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.thread
import kotlin.math.roundToInt

val LocalVaultNav = compositionLocalOf<(@Composable () -> Unit)?> { null }
val TilePalette = listOf(0xFF3D7BF7, 0xFF21CC85, 0xFFF2A93B, 0xFFEF5B5B, 0xFF9B6BFF, 0xFF1FB5D6, 0xFFE860A8).map { Color(it) }
fun tileColor(seed: String) = TilePalette[(seed.hashCode() and 0x7fffffff) % TilePalette.size]

@OptIn(ExperimentalMaterial3Api::class)
@Composable fun TopTitle(title: String, onBack: (() -> Unit)? = null, actions: @Composable RowScope.() -> Unit = {}) {
    val nav = LocalVaultNav.current
    if (onBack == null && nav != null) {
        Column(Modifier.fillMaxWidth().background(Navy)) {
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 14.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(title, color = Ink, fontSize = 28.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f)); actions()
            }
            nav()
        }
        return
    }
    TopAppBar(title = { Text(title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis) }, actions = actions,   // a second line would be cut in half
        navigationIcon = { if (onBack != null) IconButton(onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
        colors = TopAppBarDefaults.topAppBarColors(containerColor = Navy, titleContentColor = Ink, actionIconContentColor = Ink, navigationIconContentColor = Ink))
}

@Composable fun Avatar(text: String, color: Color = tileColor(text), icon: androidx.compose.ui.graphics.vector.ImageVector? = Icons.Default.Dns) {
    Box(Modifier.size(42.dp).clip(RoundedCornerShape(11.dp)).background(color), contentAlignment = Alignment.Center) {
        if (icon != null) Icon(icon, null, tint = Color.White, modifier = Modifier.size(22.dp))
        else Text(text.take(1).uppercase(), color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp)
    }
}

@Composable fun IconTile(icon: androidx.compose.ui.graphics.vector.ImageVector, color: Color) =
    Box(Modifier.size(42.dp).clip(RoundedCornerShape(11.dp)).background(color.copy(alpha = .2f)), contentAlignment = Alignment.Center) { Icon(icon, null, tint = color, modifier = Modifier.size(22.dp)) }

@Composable fun SearchField(q: String, hint: String, set: (String) -> Unit) =
    TextField(q, set, placeholder = { Text(hint, color = Muted) }, leadingIcon = { Icon(Icons.Default.Search, null, tint = Muted) }, singleLine = true,
        trailingIcon = { if (q.isNotEmpty()) IconButton({ set("") }) { Icon(Icons.Default.Close, "Clear", tint = Muted) } },
        shape = RoundedCornerShape(if (Look.p.value.glass) 22.dp else 12.dp), modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp).card(if (Look.p.value.glass) 22.dp else 12.dp, Color.Transparent),
        colors = TextFieldDefaults.colors(focusedContainerColor = CardBg, unfocusedContainerColor = CardBg, focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent, cursorColor = Accent, focusedTextColor = Ink, unfocusedTextColor = Ink))

@Composable fun Row2(title: String, subtitle: String?, lead: @Composable () -> Unit, trailing: @Composable () -> Unit = {}, card: Boolean = true, onClick: () -> Unit) {
    val m = if (card) Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).clip(RoundedCornerShape(Radius)).card().clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 11.dp)
            else Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp)
    Row(m, verticalAlignment = Alignment.CenterVertically) {
        lead(); Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = Ink, fontSize = 16.sp, fontWeight = FontWeight.Medium)
            if (!subtitle.isNullOrBlank()) Text(subtitle, color = Muted, fontSize = 13.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
        trailing()
    }
}

@Composable fun Section(text: String) = Text(text, color = Ink, fontSize = 17.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 20.dp, top = 18.dp, bottom = 6.dp))

/** Like 1.2 (1). The number in brackets starts again with every version. Google's version code can't, so it isn't shown. */
@Composable private fun appVersion(): String {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val build = BuildConfig.SHOWN_BUILD
    return remember { (runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "") + if (build.isEmpty()) "" else " ($build)" }
}

// ---------------- Hosts ----------------
@Composable fun HostsScreen() {
    val v = Vault.state.value
    var editing by remember { mutableStateOf<Host?>(null) }
    var group by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var menuFor by remember { mutableStateOf<Host?>(null) }
    var adding by remember { mutableStateOf(false) }; var imported by remember { mutableStateOf<ImportResult?>(null) }
    val ctx = androidx.compose.ui.platform.LocalContext.current; val scope = rememberCoroutineScope()
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) scope.launch {
        val text = withContext(Dispatchers.IO) { runCatching { ctx.contentResolver.openInputStream(uri)?.use { readText(it) } }.getOrNull() }
        Vault.update { v -> importHosts(text, v.hosts).let { imported = it; v.copy(hosts = v.hosts + it.new) } }
    } }
    imported?.let { r -> AlertDialog({ imported = null }, title = { Text(r.title) }, text = r.message?.let { { Text(it) } }, confirmButton = { TextButton({ imported = null }) { Text("OK") } }) }
    var toolsFor by remember { mutableStateOf<Host?>(null) }
    editing?.let { HostEditor(it) { editing = null }; return }
    toolsFor?.let { AIToolsScreen(it) { toolsFor = null }; return }
    var installFor by remember { mutableStateOf<Host?>(null) }
    installFor?.let { InstallKeyDialog(null, it) { installFor = null } }
    var ask by remember { mutableStateOf<DeleteQuestion?>(null) }
    DeleteDialog(ask) { ask = null }
    group?.let { BackHandler { group = null } }
    Scaffold(containerColor = Navy, topBar = { if (group != null) TopTitle(group!!.ifBlank { "Hosts" }, { group = null }) else TopTitle("Hosts") },
        floatingActionButton = { Box {
            FloatingActionButton({ if (group == null) adding = true else editing = Host(group = group!!) }, containerColor = Accent, contentColor = OnAccent, shape = CircleShape) { Icon(Icons.Default.Add, "Add") }
            DropdownMenu(adding, { adding = false }) {
                DropdownMenuItem({ Text("New host") }, { adding = false; editing = Host() }, leadingIcon = { Icon(Icons.Default.Dns, null) })
                DropdownMenuItem({ Text("Import hosts from a file") }, { adding = false; pick.launch(arrayOf("*/*")) }, leadingIcon = { Icon(Icons.Default.FileOpen, null) })
            } } }) { pad ->
        LazyColumn(Modifier.padding(pad).fillMaxSize()) {
            item { SearchField(query, "Search hosts") { query = it } }
            val all = v.hosts.filter { query.isBlank() || it.title.contains(query, true) || it.hostname.contains(query, true) || it.username.contains(query, true) }
            if (all.isEmpty()) item {
                Column(Modifier.fillMaxWidth().padding(40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.size(72.dp).clip(RoundedCornerShape(18.dp)).background(CardBg), contentAlignment = Alignment.Center) { Icon(Icons.Default.Dns, null, tint = Accent, modifier = Modifier.size(36.dp)) }
                    Spacer(Modifier.height(16.dp))
                    Text(if (query.isBlank()) "Create a host" else "No matching hosts", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    Text(if (query.isBlank()) "Save hosts to connect with one tap" else "Try a different search", color = Muted)
                }
            }
            val groups = all.filter { it.group.isNotBlank() }.groupBy { it.group }.toSortedMap()
            if (group == null && query.isBlank() && groups.isNotEmpty()) {
                item { Section("Groups") }
                items(groups.entries.chunked(2)) { row ->
                    Row(Modifier.padding(horizontal = 12.dp)) {
                        row.forEach { (g, l) ->
                            Row(Modifier.weight(1f).padding(4.dp).clip(RoundedCornerShape(Radius)).card().clickable { group = g }.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                IconTile(Icons.Default.Folder, Color(0xFF3D7BF7)); Spacer(Modifier.width(10.dp))
                                Column { Text(g, color = Ink, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis); Text("${l.size} host${if (l.size == 1) "" else "s"}", color = Muted, fontSize = 12.sp) }
                            }
                        }
                        if (row.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }
            val hosts = when { group != null -> all.filter { it.group == group }; query.isNotBlank() -> all; else -> all.filter { it.group.isBlank() } }
            if (hosts.isNotEmpty()) item { Section("Hosts") }
            items(hosts, key = { it.id }) { h ->
                val live = Sessions.open.any { it.host.id == h.id && it.connected.value }
                Box {
                    Row2(h.title, "ssh${if (h.username.isBlank()) "" else ", " + h.username}", { Box { Avatar(h.title)
                            if (live) Box(Modifier.align(Alignment.BottomEnd).size(12.dp).clip(CircleShape).background(Navy).padding(2.dp).clip(CircleShape).background(Accent)) } },
                        { IconButton({ menuFor = h }) { Icon(Icons.Default.MoreVert, "More", tint = Muted) } }) { Sessions.connect(h) }
                    DropdownMenu(menuFor == h, { menuFor = null }) {
                        DropdownMenuItem({ Text("Connect") }, { menuFor = null; Sessions.connect(h) }, leadingIcon = { Icon(Icons.Default.PlayArrow, null) })
                        DropdownMenuItem({ Text("Desktop") }, { menuFor = null; Sessions.openDesktop(h) }, leadingIcon = { Icon(Icons.Default.DesktopWindows, null) })
                        DropdownMenuItem({ Text("Edit") }, { menuFor = null; editing = h }, leadingIcon = { Icon(Icons.Default.Edit, null) })
                        DropdownMenuItem({ Text("Add SSH key to server") }, { menuFor = null; installFor = h }, leadingIcon = { Icon(Icons.Default.Key, null) })
                        DropdownMenuItem({ Text("Install AI tools") }, { menuFor = null; toolsFor = h }, leadingIcon = { Icon(Icons.Default.AutoAwesome, null) })
                        DropdownMenuItem({ Text("Duplicate") }, { menuFor = null; val c = h.copy(id = newId(), label = h.title + " copy")
                            Secrets.get(h.passwordAccount)?.let { Secrets.set(c.passwordAccount, it) }   // the password is stored per host id, so copy it too
                            Secrets.get(h.desktopAccount)?.let { Secrets.set(c.desktopAccount, it) }
                            Vault.upsertHost(c) }, leadingIcon = { Icon(Icons.Default.ContentCopy, null) })
                        DropdownMenuItem({ Text("Delete") }, { menuFor = null; ask = DeleteQuestion("Delete host “${h.title}”?", "Its saved password is removed too. This can't be undone.") { Vault.deleteHost(h.id) } }, leadingIcon = { Icon(Icons.Default.Delete, null) })
                    }
                }
            }
            item { Spacer(Modifier.height(90.dp)) }
        }
    }
}

/** Null when it is too large to be a list of hosts, or isn't text. */
private fun readText(from: java.io.InputStream): String? {
    val b = ByteArray(1_000_001); var n = 0
    while (n < b.size) { val k = from.read(b, n, b.size - n); if (k < 0) break; n += k }
    return if (n == b.size || (0 until n).any { b[it] == 0.toByte() }) null else String(b, 0, n).removePrefix("\uFEFF")
}

// ---------------- Install key on server ----------------
@Composable fun InstallKeyDialog(initialKey: SshKey?, initialHost: Host?, onDone: () -> Unit) {
    val v = Vault.state.value
    var keyId by remember { mutableStateOf(initialKey?.id ?: v.keys.firstOrNull()?.id) }
    var hostId by remember { mutableStateOf(initialHost?.id ?: v.hosts.firstOrNull()?.id) }
    val host = v.hosts.firstOrNull { it.id == hostId }
    var user by remember(hostId) { mutableStateOf(host?.let { h -> h.username.ifBlank { Vault.identity(h.identityId)?.username } } ?: "") }
    val saved = remember(hostId) { host?.let { Secrets.get(it.passwordAccount) } ?: "" }
    var pw by remember(hostId) { mutableStateOf("") }
    var useForHost by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var genFirst by remember { mutableStateOf(false) }
    AlertDialog({ if (!busy) onDone() }, title = { Text("Add key to server") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.verticalScroll(rememberScrollState())) {
            Text("NET SSH logs in once with your password and adds the public key to ~/.ssh/authorized_keys. After that you connect with the key — no password.", color = Muted, fontSize = 13.sp)
            if (v.keys.isEmpty()) OutlinedButton({ genFirst = true }) { Icon(Icons.Default.AutoAwesome, null); Spacer(Modifier.width(6.dp)); Text("Generate a new key first") }
            else Picker("Key", v.keys.map { it.id to "${it.label} (${it.type})" }, keyId) { keyId = it }
            Picker("Server", v.hosts.map { it.id to it.title }, hostId) { hostId = it }
            OutlinedTextField(user, { user = it }, label = { Text("Username") }, singleLine = true)
            OutlinedTextField(pw, { pw = it }, label = { Text("Server password") }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                placeholder = { if (saved.isNotEmpty()) Text("Using saved password") })
            Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(useForHost, { useForHost = it }); Text("Use this key for the host from now on", fontSize = 14.sp) }
            if (busy) Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp); Spacer(Modifier.width(10.dp)); Text("Adding key…") }
            result?.let { (ok, m) -> Text(m, color = if (ok) Accent else Danger, fontSize = 14.sp) }
        } },
        confirmButton = {
            if (result?.first == true) TextButton(onDone) { Text("Done") }
            else TextButton({
                val k = v.keys.firstOrNull { it.id == keyId }; val h = host
                if (k == null || h == null || user.isBlank()) { result = false to "Choose a key, a server and a username."; return@TextButton }
                busy = true; result = null
                val password = pw.ifEmpty { saved }
                thread {
                    val r = runCatching { KeyInstaller.install(h, user.trim(), password, k) }
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        busy = false
                        r.onSuccess { m -> result = true to m.message   // a key that doesn't work yet must not replace the login that does
                            if (useForHost && m.verified) Vault.update { s -> s.copy(hosts = s.hosts.map { if (it.id == h.id) it.copy(keyId = k.id, username = user.trim()) else it }) } }
                         .onFailure { e -> result = false to (e.message ?: "Something went wrong.") }
                    }
                }
            }, enabled = !busy) { Text("Add key") }
        },
        dismissButton = { if (result?.first != true) TextButton(onDone, enabled = !busy) { Text("Cancel") } })
    if (genFirst) TextPrompt("New Ed25519 key", "Label", "netssh-key", { genFirst = false }) { label ->
        val g = KeyGen.ed25519(label); val k = SshKey(label = label, type = "ED25519", publicKey = g.publicKey)
        Secrets.set(k.secretAccount, g.privatePem); Vault.update { it.copy(keys = it.keys + k) }; keyId = k.id; genFirst = false
    }
}

// ---------------- Vault ----------------
@Composable fun VaultScreen() {
    var sec by rememberSaveable { mutableStateOf("Hosts") }
    val chips: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("Hosts" to Icons.Default.Dns, "Keychain" to Icons.Default.Key, "Port Forwarding" to Icons.Default.SwapHoriz, "Snippets" to Icons.Default.DataObject, "Known Hosts" to Icons.Default.Fingerprint).forEach { (n, ic) ->
                val on = sec == n
                Row(Modifier.clip(RoundedCornerShape(20.dp)).card(20.dp, if (on) Accent else CardBg).clickable { sec = n }.padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(ic, null, tint = if (on) OnAccent else Muted, modifier = Modifier.size(16.dp)); Spacer(Modifier.width(6.dp))
                    Text(n, color = if (on) OnAccent else Ink, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                }
            }
        }
    }
    CompositionLocalProvider(LocalVaultNav provides chips) {
        when (sec) { "Keychain" -> KeysScreen(); "Port Forwarding" -> ForwardsScreen(null); "Snippets" -> SnippetsScreen(null); "Known Hosts" -> KnownHostsScreen(null); else -> HostsScreen() }
    }
}

// ---------------- Connections ----------------
@Composable fun ConnectionsScreen() {
    val v = Vault.state.value
    var editing by remember { mutableStateOf<Host?>(null) }
    editing?.let { h -> HostEditor(h, { Sessions.connect(it) }) { editing = null }; return }
    Scaffold(containerColor = Navy, topBar = { CompositionLocalProvider(LocalVaultNav provides {}) { TopTitle("Connections") } }) { pad ->
        LazyColumn(Modifier.padding(pad).consumeWindowInsets(pad).imePadding().fillMaxSize()) {
            item { ConnectBox { editing = it } }
            if (Sessions.open.isNotEmpty()) item { Section("Active") }
            items(Sessions.open, key = { it.id }) { s ->
                Row2(s.title.value, s.status, { Box { Avatar(s.host.title, if (s.connected.value) tileColor(s.host.title) else Color(0xFF4A5068))
                        Box(Modifier.align(Alignment.BottomEnd).size(12.dp).clip(CircleShape).background(Navy).padding(2.dp).clip(CircleShape).background(if (s.connected.value) Accent else Color(0xFFEF5B5B))) } },
                    { IconButton({ Sessions.close(s) }) { Icon(Icons.Default.Close, "Close session", tint = Muted) } }) { Sessions.active.value = s }
            }
            val recent = v.hosts.filter { h -> h.lastConnected != null && Sessions.open.none { it.host.id == h.id } }.sortedByDescending { it.lastConnected }.take(6)
            if (recent.isNotEmpty()) item { Section("Recent") }
            items(recent, key = { "r" + it.id }) { h -> Row2(h.title, "ssh${if (h.username.isBlank()) "" else ", " + h.username}", { Avatar(h.title) },
                { Icon(Icons.Default.PlayArrow, "Connect", tint = Accent) }) { Sessions.connect(h) } }
        }
    }
}

/** Connects to an address. A saved host is used as it is saved; a new one goes into the list once its sign-in works. [edit]: no username was typed, so ask for one. */
@Composable private fun ConnectBox(edit: (Host) -> Unit) {
    var text by rememberSaveable { mutableStateOf("") }; var problem by remember { mutableStateOf<String?>(null) }
    fun go() {
        if (text.isBlank()) { problem = "Type the address of a server first."; return }
        val a = parseAddress(text); problem = a.problem; if (a.problem != null) return
        val saved = Vault.s.hosts.at(a); val h = saved ?: Host(hostname = a.host, port = a.port ?: 22, username = a.user)
        text = ""
        if (saved == null && a.user.isEmpty()) edit(h) else Sessions.connect(h, fresh = saved == null)
    }
    val shape = RoundedCornerShape(14.dp)
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 6.dp).height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextField(text, { text = it; problem = null }, placeholder = { Text("user@address", color = Muted, fontFamily = FontFamily.Monospace, fontSize = 15.sp, maxLines = 1) }, singleLine = true, isError = problem != null,
            textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace, fontSize = 15.sp), shape = shape, modifier = Modifier.weight(1f).card(14.dp, Color.Transparent).semantics { contentDescription = "Address" },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Go), keyboardActions = KeyboardActions(onGo = { go() }),
            colors = TextFieldDefaults.colors(focusedContainerColor = CardBg, unfocusedContainerColor = CardBg, errorContainerColor = CardBg, focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
                errorIndicatorColor = Color.Transparent, cursorColor = Accent, focusedTextColor = Ink, unfocusedTextColor = Ink))
        Button(::go, Modifier.fillMaxHeight(), shape = shape, contentPadding = PaddingValues(horizontal = 18.dp), colors = ButtonDefaults.buttonColors(containerColor = Accent, contentColor = OnAccent)) { Text("Connect", fontSize = 16.sp.atMost(1.3f), fontWeight = FontWeight.SemiBold, maxLines = 1) }
    }
    Text(problem ?: "Type an address, user@address or ssh user@address -p 2222.", color = if (problem != null) Danger else Muted, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable fun <T> Picker(label: String, options: List<Pair<T?, String>>, selected: T?, onSelect: (T?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(open, { open = it }) {
        OutlinedTextField(options.firstOrNull { it.first == selected }?.second ?: "None", {}, readOnly = true, label = { Text(label) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(open) }, modifier = Modifier.fillMaxWidth().menuAnchor(MenuAnchorType.PrimaryNotEditable))
        ExposedDropdownMenu(open, { open = false }) { options.forEach { (v, t) -> DropdownMenuItem({ Text(t) }, { onSelect(v); open = false }) } }
    }
}

/** [saved] runs after Save, before the editor closes. */
@Composable fun HostEditor(initial: Host, saved: (Host) -> Unit = {}, onDone: () -> Unit) {
    BackHandler { onDone() }
    val v = Vault.state.value
    var label by remember { mutableStateOf(initial.label) }; var hostname by remember { mutableStateOf(initial.hostname) }
    var port by remember { mutableStateOf(initial.port.toString()) }; var user by remember { mutableStateOf(initial.username) }
    var group by remember { mutableStateOf(initial.group) }; var keyId by remember { mutableStateOf(initial.keyId) }
    var jump by remember { mutableStateOf(initial.jumpHostId) }; var snippet by remember { mutableStateOf(initial.startupSnippetId) }
    var password by remember { mutableStateOf(Secrets.get(initial.passwordAccount) ?: "") }
    var desktopPort by remember { mutableStateOf(initial.desktopPortNumber?.toString() ?: "") }; var quality by remember { mutableStateOf(RfbQuality.of(initial.desktopQuality)) }
    var viewOnly by remember { mutableStateOf(initial.desktopViewOnly != false) }; var desktopSaved by remember { mutableStateOf(Secrets.get(initial.desktopAccount) != null) }
    var error by remember { mutableStateOf<String?>(null) }
    var undo by remember { mutableStateOf(false) }; var setUp by remember { mutableStateOf(DesktopSetupMemory.has(initial)) }
    if (undo) { DesktopSetupScreen(initial, undo = true) { undo = false; setUp = DesktopSetupMemory.has(initial) }; return }
    fun save() {
        val hn = hostname.trim(); val p = port.trim().toIntOrNull()
        if (hn.isEmpty() || !hn.all { it.isLetterOrDigit() || it in ".-_:[]%" }) { error = "Enter a valid hostname or IP address."; return }
        if (p == null || p !in 1..65535) { error = "Port must be between 1 and 65535."; return }
        val dp = desktopPort.trim().let { if (it.isEmpty()) null else it.toIntOrNull() ?: 0 }
        if (dp != null && dp !in 1..65535) { error = "The desktop's port must be between 1 and 65535."; return }
        Secrets.set(initial.passwordAccount, password.ifEmpty { null }); if (!desktopSaved) Secrets.set(initial.desktopAccount, null)
        val h = initial.copy(desktopPort = dp ?: initial.desktopPort?.let { 0 },   // 0 and not null after it was set, so that clearing it syncs too
            desktopQuality = if (quality == RfbQuality.of(initial.desktopQuality)) initial.desktopQuality else quality.label, desktopViewOnly = if (viewOnly == (initial.desktopViewOnly != false)) initial.desktopViewOnly else viewOnly,
            label = label.trim(), hostname = hn, port = p, username = user.trim(), group = group.trim(), keyId = keyId, jumpHostId = jump, startupSnippetId = snippet)
        Vault.upsertHost(h); saved(h); onDone()
    }
    Scaffold(containerColor = Navy, topBar = { TopTitle(if (Vault.host(initial.id) == null) "New Host" else "Edit Host", onDone) { IconButton(::save) { Icon(Icons.Default.Check, "Save") } } }) { pad ->
        Column(Modifier.padding(pad).consumeWindowInsets(pad).imePadding().padding(horizontal = 16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(label, { label = it }, label = { Text("Label") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(hostname, { hostname = it }, label = { Text("Hostname or IP") }, singleLine = true, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            OutlinedTextField(port, { port = it }, label = { Text("Port") }, singleLine = true, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            Section("Credentials")
            Vault.identity(initial.identityId)?.let { Text("Uses the identity “${it.label.ifBlank { it.username }}” from your Apple device for what you leave empty here.", color = Muted, fontSize = 13.sp) }
            OutlinedTextField(user, { user = it }, label = { Text("Username") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(password, { password = it }, label = { Text("Password") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
            Picker("SSH Key", listOf<Pair<String?, String>>(null to "None") + v.keys.map { it.id to "${it.label} (${it.type})" }, keyId) { keyId = it }
            Section("Advanced")
            OutlinedTextField(group, { group = it }, label = { Text("Group") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Picker("Jump host", listOf<Pair<String?, String>>(null to "None") + v.hosts.filter { it.id != initial.id }.map { it.id to it.title }, jump) { jump = it }
            Picker("Startup snippet", listOf<Pair<String?, String>>(null to "None") + v.snippets.map { it.id to it.name }, snippet) { snippet = it }
            Section("Remote desktop")
            Text("VNC over SSH. The desktop is only reachable on the server itself, never from the internet.", color = Muted, fontSize = 13.sp)
            OutlinedTextField(desktopPort, { desktopPort = it }, label = { Text("Desktop port on the server") }, placeholder = { Text("Automatic (5901 or 5900)") }, singleLine = true, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            Picker("Quality", RfbQuality.entries.map { it to it.label }, quality) { quality = it ?: RfbQuality.AUTO }
            SwitchRow("Open as view only", viewOnly, "You watch. Taps and keys are sent only after you turn it off.") { viewOnly = it }
            if (desktopSaved) TextButton({ desktopSaved = false }) { Text("Forget the desktop's password", color = Danger) }
            if (setUp) TextButton({ undo = true }) { Text("Undo the desktop setup…", color = Danger) }
            Spacer(Modifier.height(40.dp))
        }
    }
    error?.let { AlertDialog({ error = null }, confirmButton = { TextButton({ error = null }) { Text("OK") } }, title = { Text("Invalid host") }, text = { Text(it) }) }
}

// ---------------- Keychain ----------------
@Composable fun KeysScreen() {
    val v = Vault.state.value
    var menu by remember { mutableStateOf(false) }
    var paste by remember { mutableStateOf(false) }
    var gen by remember { mutableStateOf(false) }
    var show by remember { mutableStateOf<SshKey?>(null) }
    var install by remember { mutableStateOf<SshKey?>(null) }
    install?.let { InstallKeyDialog(it, null) { install = null } }
    var ask by remember { mutableStateOf<DeleteQuestion?>(null) }
    DeleteDialog(ask) { ask = null }
    Scaffold(containerColor = Navy, topBar = { TopTitle("Keychain") },
        floatingActionButton = { Box {
            FloatingActionButton({ menu = true }, containerColor = Accent, contentColor = OnAccent, shape = CircleShape) { Icon(Icons.Default.Add, "Add key") }
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem({ Text("Generate Ed25519 key") }, { menu = false; gen = true }, leadingIcon = { Icon(Icons.Default.AutoAwesome, null) })
                DropdownMenuItem({ Text("Paste private key") }, { menu = false; paste = true }, leadingIcon = { Icon(Icons.Default.ContentPaste, null) })
            } } }) { pad ->
        LazyColumn(Modifier.padding(pad).fillMaxSize()) {
            if (v.keys.isEmpty()) item { Text("No keys yet. Generate a new Ed25519 key or paste an existing private key.", color = Muted, modifier = Modifier.padding(24.dp)) }
            items(v.keys, key = { it.id }) { k -> Row2(k.label, "Key type: ${k.type}", { IconTile(Icons.Default.Key, Color(0xFFF2A93B)) },
                { IconButton({ install = k }) { Icon(Icons.Default.Upload, "Add to server", tint = Accent) } }) { show = k } }
        }
    }
    if (gen) TextPrompt("New Ed25519 key", "Label", "netssh-key", { gen = false }) { label ->
        val g = KeyGen.ed25519(label); val k = SshKey(label = label, type = "ED25519", publicKey = g.publicKey)
        Secrets.set(k.secretAccount, g.privatePem); Vault.update { it.copy(keys = it.keys + k) }; gen = false; show = k
    }
    if (paste) PasteKeyDialog { paste = false }
    show?.let { k -> AlertDialog({ show = null }, title = { Text(k.label) },
        text = { Column { Text("Public key — add it to ~/.ssh/authorized_keys on your server:", color = Muted); Spacer(Modifier.height(8.dp))
            Text(k.publicKey, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
            Spacer(Modifier.height(12.dp))
            Button({ install = k; show = null }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = Accent, contentColor = OnAccent)) {
                Icon(Icons.Default.Upload, null); Spacer(Modifier.width(8.dp)); Text("Add to a server") } } },
        confirmButton = { TextButton({ Clip.copy(k.publicKey); show = null }) { Text("Copy public key") } },
        dismissButton = { TextButton({
            show = null
            val used = when (val n = v.hosts.count { it.keyId == k.id }) { 0 -> ""; 1 -> "1 host uses this key. It will need a saved password instead. "; else -> "$n hosts use this key. They will need a saved password instead. " }
            ask = DeleteQuestion("Delete key “${k.label}”?", used + "The private key is removed from this phone and can't be recovered.") {
                Secrets.set(k.secretAccount, null); Secrets.set(k.passphraseAccount, null); Vault.update { s -> s.copy(keys = s.keys.filter { it.id != k.id }, deleted = s.deleted + k.id) } }
        }) { Text("Delete", color = Danger) } }) }
}

@Composable fun PasteKeyDialog(onDone: () -> Unit) {
    var label by remember { mutableStateOf("") }; var pem by remember { mutableStateOf("") }; var pp by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(onDone, title = { Text("Paste private key") }, text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(label, { label = it }, label = { Text("Label") }, singleLine = true)
        OutlinedTextField(pem, { pem = it }, label = { Text("Private key (PEM / OpenSSH)", maxLines = 1, overflow = TextOverflow.Ellipsis) }, minLines = 5, maxLines = 8, textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp))
        OutlinedTextField(pp, { pp = it }, label = { Text("Passphrase (optional)", maxLines = 1) }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
        error?.let { Text(it, color = Danger) } } },
        confirmButton = { TextButton({
            val r = runCatching { KeyGen.importKey(pem, pp, label.ifBlank { "key" }) }
            r.onSuccess { i ->
                val k = SshKey(label = label.ifBlank { "key" }, type = when { i.type.contains("ed25519") -> "ED25519"; i.type.contains("rsa") -> "RSA"; else -> "ECDSA" }, publicKey = i.publicKey)
                Secrets.set(k.secretAccount, i.privateKey); Secrets.set(k.passphraseAccount, i.passphrase); Vault.update { it.copy(keys = it.keys + k) }; onDone()
            }.onFailure { error = friendlySshError(it) }
        }) { Text("Save") } }, dismissButton = { TextButton(onDone) { Text("Cancel") } })
}

@Composable fun TextPrompt(title: String, label: String, initial: String, onDismiss: () -> Unit, onOk: (String) -> Unit) {
    var t by remember { mutableStateOf(initial) }
    AlertDialog(onDismiss, title = { Text(title) }, text = { OutlinedTextField(t, { t = it }, label = { Text(label) }, singleLine = true) },
        confirmButton = { TextButton({ if (t.isNotBlank()) onOk(t.trim()) }) { Text("OK") } }, dismissButton = { TextButton(onDismiss) { Text("Cancel") } })
}

/** Asked before anything the user made is deleted; [delete] runs only after a tap on Delete. */
class DeleteQuestion(val title: String, val text: String = "This can't be undone.", val yes: String = "Delete", val delete: () -> Unit)

@Composable fun DeleteDialog(q: DeleteQuestion?, onDone: () -> Unit) {
    if (q == null) return
    val ready = readyToAnswer(q)
    AlertDialog({ if (ready) onDone() }, title = { Text(q.title) }, text = { Text(q.text) },
        confirmButton = { TextButton({ onDone(); q.delete() }, enabled = ready, colors = ButtonDefaults.textButtonColors(contentColor = Danger)) { Text(q.yes) } },
        dismissButton = { TextButton(onDone, enabled = ready) { Text("Cancel") } })
}

// ---------------- Snippets ----------------
@Composable fun SnippetsScreen(runIn: SshSession?, onClose: (() -> Unit)? = null) {
    val v = Vault.state.value
    var edit by remember { mutableStateOf<Snippet?>(null) }
    var ask by remember { mutableStateOf<DeleteQuestion?>(null) }
    var asking by remember { mutableStateOf<Snippet?>(null) }
    fun run(s: Snippet, values: Map<String, String> = emptyMap()) { runIn?.send(s.filled(values)); onClose?.invoke() }
    fun tapped(s: Snippet) = if (s.variables.isEmpty()) run(s) else asking = s
    BackHandler(onClose != null) { onClose?.invoke() }
    asking?.let { s ->
        val values = remember(s) { mutableStateMapOf<String, String>() }
        AlertDialog({ asking = null }, title = { Text(s.name) }, text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            s.variables.forEach { n -> OutlinedTextField(values[n] ?: "", { values[n] = it }, label = { Text(n) }, singleLine = true) } } },
            confirmButton = { TextButton({ asking = null; run(s, values) }, enabled = s.variables.all { !values[it].isNullOrEmpty() }) { Text("Run") } },
            dismissButton = { TextButton({ asking = null }) { Text("Cancel") } })
    }
    Scaffold(containerColor = Navy, topBar = { TopTitle("Snippets", onClose) },
        floatingActionButton = { FloatingActionButton({ edit = Snippet(name = "", script = "") }, containerColor = Accent, contentColor = OnAccent, shape = CircleShape) { Icon(Icons.Default.Add, "Add snippet") } }) { pad ->
        LazyColumn(Modifier.padding(pad).fillMaxSize()) {
            if (v.snippets.isEmpty()) item { Text("Save commands you run often and run them with one tap.", color = Muted, modifier = Modifier.padding(24.dp)) }
            items(v.snippets, key = { it.id }) { s ->
                Row2(s.name, s.script.lines().first(), { IconTile(Icons.Default.DataObject, Color(0xFF9B6BFF)) },
                    { if (runIn != null) IconButton({ tapped(s) }) { Icon(Icons.Default.PlayArrow, "Run", tint = Accent) } }) {
                    if (runIn != null) tapped(s) else edit = s }
            }
        }
    }
    edit?.let { s ->
        var name by remember(s) { mutableStateOf(s.name) }; var script by remember(s) { mutableStateOf(s.script) }
        AlertDialog({ edit = null }, title = { Text(if (s.name.isEmpty()) "New snippet" else "Edit snippet") }, text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true)
            OutlinedTextField(script, { script = it }, label = { Text("Command") }, minLines = 3, textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace)) } },
            confirmButton = { TextButton({ if (name.isNotBlank() && script.isNotBlank()) { val n = s.copy(name = name.trim(), script = script)
                Vault.update { st -> st.copy(snippets = if (st.snippets.any { it.id == n.id }) st.snippets.map { if (it.id == n.id) n else it } else st.snippets + n) }; edit = null } }) { Text("Save") } },
            dismissButton = { if (s.name.isEmpty()) TextButton({ edit = null }) { Text("Cancel") } else TextButton({   // this dialog stays open below the question, so Cancel there loses no edits
                ask = DeleteQuestion("Delete snippet “${s.name}”?") { Vault.update { st -> st.copy(snippets = st.snippets.filter { it.id != s.id }, deleted = st.deleted + s.id) }; edit = null }
            }) { Text("Delete") } })
    }
    DeleteDialog(ask) { ask = null }
}

// ---------------- Settings ----------------
@Composable fun SettingsScreen() {
    val v = Vault.state.value; val st = v.settings
    var page by remember { mutableStateOf("") }
    when (page) { "known" -> { KnownHostsScreen { page = "" }; return }; "fwd" -> { ForwardsScreen { page = "" }; return }; "account" -> { AccountScreen { page = "" }; return }; "sync" -> { SyncScreen { page = "" }; return } }
    fun set(f: (Settings) -> Settings) = Vault.update { it.copy(settings = f(it.settings)) }
    val uri = LocalUriHandler.current
    val ctx = androidx.compose.ui.platform.LocalContext.current
    Scaffold(containerColor = Navy, topBar = { CompositionLocalProvider(LocalVaultNav provides {}) { TopTitle("Settings") } }) { pad ->
        Column(Modifier.padding(pad).verticalScroll(rememberScrollState())) {
            Section("Sync")
            Row2(if (SyncCenter.provider.value == "gdrive") "Google Drive" else "Sync is off",
                if (SyncCenter.provider.value == "gdrive") SyncCenter.lastSync.value?.let { "Last synced " + java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it)) } ?: "Not synced yet"
                else "Keep hosts, keys and snippets the same on all your devices",
                { Icon(Icons.Default.Sync, null, tint = Accent) }, card = false) { page = "sync" }
            if (Account.session.value != null) Row2("Old NET SSH account", "Sync no longer uses an account. You can sign out.",
                { Icon(Icons.Default.AccountCircle, null, tint = Muted) }, card = false) { page = "account" }
            Section("Appearance")
            ChoiceRow("Style", STYLES, st.uiStyle, ::styleLabel) { c -> set { it.copy(uiStyle = c) } }
            ChoiceRow("Mode", APPEARANCES, st.appearance) { c -> set { it.copy(appearance = c) } }
            Section("Terminal")
            Text("Theme", color = Ink, modifier = Modifier.padding(horizontal = 16.dp))
            Row(Modifier.padding(16.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Themes.forEach { t -> Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.clickable { set { it.copy(theme = t.name) } }) {
                    Box(Modifier.size(64.dp, 44.dp).clip(RoundedCornerShape(8.dp)).background(Color(t.bg)).then(if (st.theme == t.name) Modifier.background(Color(t.bg)) else Modifier), contentAlignment = Alignment.Center) {
                        Text("\$_", color = Color(t.fg), fontFamily = FontFamily.Monospace) }
                    Text(t.name, color = if (st.theme == t.name) Accent else Muted, fontSize = 11.sp) } }
            }
            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                var size by remember(st.fontSize) { mutableFloatStateOf(st.fontSize.toFloat()) }   // saved when the finger is lifted
                Text("Font size ${size.roundToInt()}", color = Ink, modifier = Modifier.width(110.dp))
                Slider(size, { size = it }, onValueChangeFinished = { set { it.copy(fontSize = size.roundToInt()) } }, valueRange = 8f..24f, modifier = Modifier.weight(1f))
            }
            SwitchRow("Backspace sends Ctrl+H", st.backspaceCtrlH) { b -> set { it.copy(backspaceCtrlH = b) } }
            SwitchRow("Keep screen on during sessions", st.keepScreenOn) { b -> set { it.copy(keepScreenOn = b) } }
            Section("Security")
            SwitchRow("Lock with fingerprint / screen lock", st.biometricLock) { b -> set { it.copy(biometricLock = b) } }
            SwitchRow("Block screenshots", st.blockScreenshots, "Also hides NET SSH in the recent apps list") { b -> set { it.copy(blockScreenshots = b) } }
            if (CrashReporting.hasKey) SwitchRow("Send crash reports", st.sendCrashReports, "If NET SSH crashes, send an anonymous report so the bug can be fixed. Reports never include your hosts, usernames, keys, passwords or terminal text.") { b ->
                set { it.copy(sendCrashReports = b) }; CrashReporting.apply(ctx)
            }
            Row2("Known Hosts", "${v.knownHosts.size} trusted", { Icon(Icons.Default.Fingerprint, null, tint = Muted) }, card = false) { page = "known" }
            Section("Networking")
            Row2("Port Forwarding", "${v.forwards.size} rule${if (v.forwards.size == 1) "" else "s"}", { Icon(Icons.Default.SwapHoriz, null, tint = Accent) }, card = false) { page = "fwd" }
            Section("About")
            Column(Modifier.padding(horizontal = 16.dp).fillMaxWidth().clip(RoundedCornerShape(Radius)).card()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Free. No account needed. No ads.", color = Ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    Text("Your servers stay on this phone unless you turn on sync. Sync is encrypted and uses your own Google Drive.", color = Ink, fontSize = 14.sp)
                }
                HorizontalDivider(color = Chip)
                AboutLink("Privacy Policy", Icons.Default.Shield) { uri.openUri("https://ismailahmedmv.github.io/netssh/privacy.html") }
                HorizontalDivider(color = Chip)
                AboutLink("Support", Icons.AutoMirrored.Filled.HelpOutline) { uri.openUri("https://ismailahmedmv.github.io/netssh/support.html") }
                HorizontalDivider(color = Chip)
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 14.dp)) { Text("Version", color = Ink, fontSize = 16.sp, modifier = Modifier.weight(1f)); Text(appVersion(), color = Muted, fontSize = 16.sp) }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable private fun AboutLink(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, open: () -> Unit) =
    Row(Modifier.fillMaxWidth().clickable(onClickLabel = "Open the website", role = Role.Button, onClick = open).padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = Accent); Spacer(Modifier.width(14.dp)); Text(label, color = Ink, fontSize = 16.sp, modifier = Modifier.weight(1f))
        Icon(Icons.AutoMirrored.Filled.OpenInNew, null, tint = Muted, modifier = Modifier.size(18.dp))
    }

@Composable fun ChoiceRow(label: String, options: List<String>, sel: String, show: (String) -> String = { it }, pick: (String) -> Unit) =
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = Ink, modifier = Modifier.widthIn(min = 70.dp).padding(end = 8.dp), maxLines = 1)
        Row(Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).background(Chip).padding(3.dp)) {
            options.forEach { o -> val on = o == sel
                Box(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(if (on) Accent else Color.Transparent).clickable { pick(o) }.padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                    Text(show(o), color = if (on) OnAccent else Ink, fontSize = 13.sp.atMost(1.4f), fontWeight = FontWeight.Medium, maxLines = 1) } }
        }
    }

@Composable fun SwitchRow(t: String, on: Boolean, subtitle: String? = null, set: (Boolean) -> Unit) =
    Row(Modifier.fillMaxWidth().clickable { set(!on) }.padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) { Text(t, color = Ink); if (subtitle != null) Text(subtitle, color = Muted, fontSize = 13.sp) }
        Switch(on, set)
    }

@Composable fun KnownHostsScreen(onBack: (() -> Unit)?) {
    BackHandler(onBack != null) { onBack?.invoke() }
    val v = Vault.state.value
    var ask by remember { mutableStateOf<DeleteQuestion?>(null) }
    DeleteDialog(ask) { ask = null }
    Scaffold(containerColor = Navy, topBar = { TopTitle("Known Hosts", onBack) }) { pad ->
        LazyColumn(Modifier.padding(pad)) {
            if (v.knownHosts.isEmpty()) item { Text("Hosts you trust are listed here.", color = Muted, modifier = Modifier.padding(24.dp)) }
            items(v.knownHosts, key = { it.host }) { k -> Row2(k.host, "${k.type} ${k.fingerprint}", { IconTile(Icons.Default.Fingerprint, Color(0xFF1FB5D6)) },
                { IconButton({ ask = DeleteQuestion("Delete known host “${k.host}”?") { Vault.update { s -> s.copy(knownHosts = s.knownHosts.filter { it.host != k.host }) } } }) { Icon(Icons.Default.Delete, "Remove", tint = Muted) } }) {} }
        }
    }
}

@Composable fun ForwardsScreen(onBack: (() -> Unit)?) {
    BackHandler(onBack != null) { onBack?.invoke() }
    val v = Vault.state.value
    var editing by remember { mutableStateOf<PortForward?>(null) }
    var ask by remember { mutableStateOf<DeleteQuestion?>(null) }
    editing?.let { ForwardEditor(it) { editing = null }; return }
    DeleteDialog(ask) { ask = null }
    Scaffold(containerColor = Navy, topBar = { TopTitle("Port Forwarding", onBack) },
        floatingActionButton = { FloatingActionButton({ editing = PortForward(label = "", hostId = v.hosts.firstOrNull()?.id ?: "", localPort = 8080, remoteHost = "127.0.0.1", remotePort = 80) }, containerColor = Accent, contentColor = OnAccent, shape = CircleShape) { Icon(Icons.Default.Add, "Add rule") } }) { pad ->
        LazyColumn(Modifier.padding(pad).fillMaxSize()) {
            item { Text(FORWARD_NOTE + if (v.forwards.all { it.enabled }) "" else " A rule marked off was turned off in the Windows app and doesn't start here.", color = Muted, fontSize = 13.sp, modifier = Modifier.padding(16.dp)) }
            items(v.forwards, key = { it.id }) { f ->
                val what = f.summary(Vault.host(f.hostId)?.title ?: "a deleted host")
                Row2(f.label.ifBlank { "Rule" }, if (f.enabled) what else "$what (off)", { IconTile(Icons.Default.SwapHoriz, if (f.enabled) Accent else Muted) },
                    { IconButton({ ask = DeleteQuestion("Delete port forward “${f.label.ifBlank { what }}”?") { Vault.update { s -> s.copy(forwards = s.forwards.filter { it.id != f.id }) } } }) { Icon(Icons.Default.Delete, "Delete", tint = Muted) } }) { editing = f } }
            item { Spacer(Modifier.height(90.dp)) }
        }
    }
}

private const val FORWARD_NOTE = "Rules start when you connect to their host and stop when that session closes."

@Composable fun ForwardEditor(rule: PortForward, onDone: () -> Unit) {
    BackHandler { onDone() }
    val v = Vault.state.value
    var kind by rememberSaveable { mutableStateOf(rule.kind) }; var label by rememberSaveable { mutableStateOf(rule.label) }; var hostId by rememberSaveable { mutableStateOf(rule.hostId) }
    var port by rememberSaveable { mutableStateOf(rule.localPort.toString()) }; var to by rememberSaveable { mutableStateOf(rule.remoteHost) }; var toPort by rememberSaveable { mutableStateOf(rule.remotePort.toString()) }
    var problem by remember { mutableStateOf<String?>(null) }
    val remote = kind == "remote"; val dynamic = kind == "dynamic"
    fun save() {
        val p = port.trim().toIntOrNull(); val tp = toPort.trim().toIntOrNull(); val first = if (remote) 1 else 1024
        problem = when {
            v.hosts.none { it.id == hostId } -> if (v.hosts.isEmpty()) "Add a host first. The rule starts when you connect to it." else "Choose a host. The rule starts when you connect to it."
            p == null || p !in first..65535 -> "The ${if (remote) "port on the server" else "local port"} must be between $first and 65535."
            !dynamic && !validHost(to.trim()) -> "Enter the destination address, such as 127.0.0.1 or db.example.com."
            !dynamic && (tp == null || tp !in 1..65535) -> "The destination port must be between 1 and 65535."
            else -> null
        }
        if (problem != null) return
        // A dynamic rule has no destination, so what isn't shown stays as it was.
        val n = rule.copy(kind = kind, label = label.trim(), hostId = hostId, localPort = p!!, remoteHost = if (dynamic) rule.remoteHost else to.trim(), remotePort = if (dynamic) rule.remotePort else tp!!)
        Vault.update { s -> s.copy(forwards = if (s.forwards.any { it.id == n.id }) s.forwards.map { if (it.id == n.id) n.copy(enabled = it.enabled) else it } else s.forwards + n) }
        onDone()
    }
    val number = KeyboardOptions(keyboardType = KeyboardType.Number); val wide = Modifier.fillMaxWidth()
    Scaffold(containerColor = Navy, topBar = { TopTitle(if (v.forwards.any { it.id == rule.id }) "Edit port forward" else "New port forward", onDone) }) { pad ->
        Column(Modifier.padding(pad).consumeWindowInsets(pad).imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Segments(listOf("local" to "Local", "remote" to "Remote", "dynamic" to "Dynamic"), kind) { kind = it; problem = null }
            Text(when (kind) {
                "remote" -> "Opens a port on the server and sends it to an address this phone can reach."
                "dynamic" -> "Turns NET SSH into a SOCKS proxy on this phone. Apps that use it reach the internet through the server."
                else -> "Opens a port on this phone and sends it to an address the server can reach."
            }, color = Ink, fontSize = 15.sp)
            OutlinedTextField(label, { label = it }, wide, label = { Text("Label") }, singleLine = true)
            Picker("Host", v.hosts.map { it.id to it.title }, hostId) { hostId = it ?: "" }
            OutlinedTextField(port, { port = it }, wide, label = { Text(if (remote) "Port on the server" else "Local port") }, singleLine = true, keyboardOptions = number)
            if (!dynamic) {
                OutlinedTextField(to, { to = it }, wide, label = { Text("Destination address") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                OutlinedTextField(toPort, { toPort = it }, wide, label = { Text("Destination port") }, singleLine = true, keyboardOptions = number)
            }
            problem?.let { Text(it, color = Danger, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
            Button(::save, wide.heightIn(min = 52.dp), shape = RoundedCornerShape(14.dp), colors = ButtonDefaults.buttonColors(containerColor = Accent, contentColor = OnAccent)) { Text("Save", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) }
            Text(FORWARD_NOTE, color = Muted, fontSize = 13.sp); Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable private fun Segments(options: List<Pair<String, String>>, selected: String, pick: (String) -> Unit) =
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Chip).padding(3.dp).selectableGroup()) {
        options.forEach { (id, name) -> val on = id == selected
            Box(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(if (on) Accent else Color.Transparent).selectable(on, role = Role.RadioButton) { pick(id) }.heightIn(min = 42.dp).padding(horizontal = 4.dp), contentAlignment = Alignment.Center) {
                Text(name, color = if (on) OnAccent else Ink, fontSize = 15.sp.atMost(1.4f), fontWeight = FontWeight.Medium, maxLines = 1) } }
    }

// ---------------- Account & Sync ----------------
@Composable fun AccountScreen(onBack: () -> Unit) {
    BackHandler { onBack() }
    val acct = Account.session.value; val busy = Account.busy.value; val uri = LocalUriHandler.current
    var emailDlg by remember { mutableStateOf(false) }; var passDlg by remember { mutableStateOf(false) }; var confirmDelete by remember { mutableStateOf(false) }
    Scaffold(containerColor = Navy, topBar = { TopTitle("Account & Sync", onBack) }) { pad ->
        Column(Modifier.padding(pad).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.height(16.dp))
            Box(Modifier.size(84.dp).clip(RoundedCornerShape(22.dp)).background(Color(0xFF151B2E)), contentAlignment = Alignment.Center) {
                Text(">_", color = Cyan, fontSize = 34.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold) }
            Spacer(Modifier.height(12.dp))
            if (acct == null) {
                Text("NET SSH", color = Ink, fontSize = 28.sp, fontWeight = FontWeight.Bold)
                Text("Sign in to sync hosts, keys and snippets across iPhone, Android and more — end-to-end encrypted.", color = Muted, fontSize = 15.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.padding(vertical = 8.dp))
                if (!SyncConfig.configured) Text("Sync is not available in this build yet.", color = Color(0xFFFF9F0A), fontSize = 13.sp)
                Spacer(Modifier.height(12.dp))
                AuthButton("Continue with Google", Icons.Default.AccountCircle, SyncConfig.configured && !busy) { Account.signInStarted(); uri.openUri(Account.oauthUrl("google")) }
                // No Apple button on Android: Apple's web sign-in needs a secret that expires every 6 months.
                // Accounts made with Apple on iPhone/iPad/Mac can still be reached here with Google or email when the email matches.
                AuthButton("Continue with Email", Icons.Default.Email, SyncConfig.configured && !busy) { emailDlg = true }
                TextButton(onBack) { Text("Continue without an account", color = Accent, fontWeight = FontWeight.SemiBold) }
            } else {
                Text(acct.email.ifBlank { "Signed in" }, color = Ink, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                Text(Account.lastSync.value?.let { "Last synced " + java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it)) } ?: "Not synced yet", color = Muted)
                Spacer(Modifier.height(16.dp))
                if (!Account.hasSyncPassword) Text("Choose a sync password. It encrypts your vault before it leaves this device — use the same one on all your devices. It can't be recovered.", color = Muted, fontSize = 13.sp)
                AuthButton(if (Account.hasSyncPassword) "Change sync password" else "Set sync password", Icons.Default.Lock, !busy) { passDlg = true }
                AuthButton("Sync now", Icons.Default.Sync, !busy && Account.hasSyncPassword, primary = true) { Account.syncNow() }
                AuthButton("Sign out", Icons.AutoMirrored.Filled.ArrowBack, !busy) { Account.signOut() }
                TextButton({ confirmDelete = true }, enabled = !busy) { Text("Delete account", color = Danger) }
                // Sign-in methods. No Apple row on Android.
                LaunchedEffect(acct.userId) { Account.loadIdentities() }
                val ids = Account.identities.value
                Text("SIGN-IN METHODS", color = Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 6.dp))
                Column(Modifier.fillMaxWidth().card()) {
                    ids["email"]?.let { MethodRow(Icons.Default.Email, "Email", it, true, "Signed in", !busy) {} }
                    MethodRow(Icons.Default.AccountCircle, "Google", ids["google"], ids.containsKey("google"), "Linked", !busy) { Account.linkGoogle { u -> uri.openUri(u) } }
                }
                Text("Link Google to sign in to this same account and vault either way.", color = Muted, fontSize = 13.sp, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
            }
            if (busy) CircularProgressIndicator(Modifier.padding(12.dp))
            Account.status.value.takeIf { it.isNotEmpty() }?.let { Text(it, color = Muted, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.padding(12.dp)) }
            Row(Modifier.padding(vertical = 16.dp).fillMaxWidth().card().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                IconTile(Icons.Default.Shield, Accent); Spacer(Modifier.width(12.dp))
                Column { Text("End-to-end encrypted", color = Ink, fontWeight = FontWeight.SemiBold); Text("Only your devices can read your vault. We never see your hosts, keys or passwords.", color = Muted, fontSize = 13.sp) }
            }
        }
    }
    if (emailDlg) {
        var email by remember { mutableStateOf("") }; var pw by remember { mutableStateOf("") }
        AlertDialog({ emailDlg = false }, title = { Text("Continue with Email") }, text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("We'll email you a sign-in link. If your account has a password, enter it to sign in right away.", color = Muted, fontSize = 13.sp)
            OutlinedTextField(email, { email = it }, label = { Text("Email") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email))
            OutlinedTextField(pw, { pw = it }, label = { Text("Password (optional)") }, singleLine = true,
                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
            Text(Account.status.value, color = Muted, fontSize = 13.sp) } },
            confirmButton = { TextButton({
                // With a password: sign in now (store review demo account). Without: email a sign-in link.
                if (pw.isEmpty()) Account.sendEmailCode(email.trim()) {} else { Account.signInWithPassword(email.trim(), pw); emailDlg = false }
            }, enabled = !Account.busy.value && email.contains("@")) { Text("Continue") } },
            dismissButton = { TextButton({ emailDlg = false }) { Text("Cancel") } })
    }
    if (passDlg) {
        var p1 by remember { mutableStateOf("") }; var p2 by remember { mutableStateOf("") }
        AlertDialog({ passDlg = false }, title = { Text("Sync password") }, text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(p1, { p1 = it }, label = { Text("Sync password (min 8)") }, singleLine = true, visualTransformation = PasswordVisualTransformation())
            OutlinedTextField(p2, { p2 = it }, label = { Text("Repeat") }, singleLine = true, visualTransformation = PasswordVisualTransformation()) } },
            confirmButton = { TextButton({ Account.setSyncPassword(p1); passDlg = false; Account.status.value = "Sync password saved on this device." }, enabled = p1.length >= 8 && p1 == p2) { Text("Save") } },
            dismissButton = { TextButton({ passDlg = false }) { Text("Cancel") } })
    }
    if (confirmDelete) AlertDialog({ confirmDelete = false }, title = { Text("Delete account?") },
        text = { Text("This permanently deletes your account and the encrypted vault stored for sync. Hosts and keys on this device are kept.") },
        confirmButton = { TextButton({ confirmDelete = false; Account.deleteAccount() }) { Text("Delete", color = Danger) } },
        dismissButton = { TextButton({ confirmDelete = false }) { Text("Cancel") } })
}

@Composable private fun MethodRow(icon: androidx.compose.ui.graphics.vector.ImageVector, name: String, detail: String?, linked: Boolean, status: String, enabled: Boolean, link: () -> Unit) =
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = Ink); Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(name, color = Ink, fontWeight = FontWeight.SemiBold)
            Text(if (linked) detail?.ifBlank { null } ?: "Linked" else "Not linked", color = Muted, fontSize = 13.sp, maxLines = 1)
        }
        if (linked) Text("$status ✓", color = Color(0xFF30D158), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        else TextButton(link, enabled = enabled) { Text("Link $name", color = Accent, fontWeight = FontWeight.SemiBold) }
    }

@Composable fun AuthButton(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, enabled: Boolean, primary: Boolean = false, onClick: () -> Unit) =
    Row(Modifier.padding(vertical = 5.dp).fillMaxWidth().height(52.dp).clip(RoundedCornerShape(if (Look.p.value.glass) 26.dp else 14.dp))
        .card(if (Look.p.value.glass) 26.dp else 14.dp, if (primary) Accent else CardBg).clickable(enabled = enabled, onClick = onClick),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        val c = if (primary) OnAccent else Ink
        Icon(icon, null, tint = c.copy(alpha = if (enabled) 1f else .4f)); Spacer(Modifier.width(10.dp))
        Text(label, color = c.copy(alpha = if (enabled) 1f else .4f), fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
    }
