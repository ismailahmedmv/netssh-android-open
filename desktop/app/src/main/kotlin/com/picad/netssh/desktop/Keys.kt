package com.picad.netssh.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.picad.netssh.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.FileDialog
import java.awt.Frame
import java.awt.datatransfer.StringSelection
import java.io.File
import javax.swing.SwingUtilities

/** [choose] asks for a file. Tests give their own. */
@Composable fun KeysPage(app: App, choose: ((File) -> Unit) -> Unit = ::chooseKeyFile) {
    val v by Vault.state.collectAsState()
    var making by remember { mutableStateOf(false) }; var importing by remember { mutableStateOf(false) }
    var open by remember { mutableStateOf<String?>(null) }; var deleting by remember { mutableStateOf<SshKey?>(null) }
    // Sync and an import can bring a private key without a change of the vault, so look again after both.
    val synced by SyncCenter.lastSync.collectAsState()
    val lost = remember(v.keys, synced, importing) { v.keys.mapNotNull { k -> (if (!Secrets.has(k.secretAccount)) MISSING else if (Secrets.unreadable(k.secretAccount)) LOCKED else null)?.let { k.id to it } }.toMap() }
    val copy = copier(app)
    Column(Modifier.fillMaxSize(), Arrangement.spacedBy(18.dp)) {
        PageTitle("Keychain") { Btn("Import Key") { importing = true }; Btn("New Key", kind = Kind.PRIMARY, icon = Icon.PLUS) { making = true } }
        if (v.keys.isEmpty()) Empty("No keys yet", "Make a new Ed25519 key or import a private key you already have.")
        else ListCard(Modifier.weight(1f, false)) {
            itemsIndexed(v.keys, { _, k -> k.id }) { i, k ->
                ListRow(k.label, "${keyType(k.type)}  ${shortKey(k.publicKey)}", Icon.KEY, { open = k.id }, listOf(MenuItem("Copy public key") { copy(k.publicKey) {} },
                    MenuItem("Add to a server") { app.installing = null to k }, MenuItem("Rename") { open = k.id }, MenuItem("Delete", danger = true) { deleting = k }), i == v.keys.lastIndex) {
                    lost[k.id]?.let { Txt(it, size = 12.sp, color = Ui.danger) }
                    Btn("Add to a server", height = 32.dp) { app.installing = null to k }
                }
            }
        }
    }
    if (making) NewKey(app) { id -> making = false; open = id }
    if (importing) ImportKey(app, choose) { importing = false }
    v.keys.firstOrNull { it.id == open }?.let { k -> key(k.id) { KeyDialog(app, k, lost[k.id], copy, { deleting = k }) { open = null } } }
    deleting?.let { k ->
        val users = v.hosts.filter { it.keyId == k.id }.map { it.title }
        Confirm("Delete ${k.label}?", (if (users.isEmpty()) "" else "${inWords(users)} ${if (users.size == 1) "uses" else "use"} this key and will have no key after this. ") +
            "The key is deleted from this PC and, if sync is on, from your other devices. This can't be undone.", "Delete", true, onClose = { deleting = null }) {
            app.save {
                Vault.update { s -> s.copy(keys = s.keys.filter { it.id != k.id }, hosts = s.hosts.map { if (it.keyId == k.id) it.copy(keyId = null) else it }, deleted = s.deleted + k.id) }
                Secrets.setAll(mapOf(k.secretAccount to null, k.passphraseAccount to null))
            }
        }
    }
}

private const val MISSING = "Private key is missing on this PC"
/** For example after someone else reset the Windows password. */
private const val LOCKED = "This Windows account can't read the private key"

/** The first characters are the same for every key of a type, so the end is what tells two keys apart. */
private fun shortKey(publicKey: String) = keyPart(publicKey).let { if (it.length <= 48) it else it.take(16) + "…" + it.takeLast(24) }
/** The key itself, without its type and comment. */
private fun keyPart(publicKey: String) = publicKey.trim().split(' ').let { it.getOrNull(1) ?: it[0] }

/** "A", "A and B", "A, B and C". */
internal fun inWords(names: List<String>) = if (names.size < 2) names.joinToString() else names.dropLast(1).joinToString() + " and " + names.last()

/** Copies a text, then calls back. On Windows this fails while another program has the clipboard open. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable internal fun copier(app: App): (String, () -> Unit) -> Unit {
    val clipboard = LocalClipboard.current; val scope = rememberCoroutineScope()
    return { text, done -> scope.launch {
        try { clipboard.setClipEntry(ClipEntry(StringSelection(text))); done() } catch (e: CancellationException) { throw e } catch (_: Exception) { app.problem = "The clipboard is in use by another program. Try again." }
    } }
}

@Composable private fun KeyDialog(app: App, k: SshKey, lost: String?, copy: (String, () -> Unit) -> Unit, delete: () -> Unit, onClose: () -> Unit) {
    val was = remember { k.label }; var label by remember { mutableStateOf(was) }; var problem by remember { mutableStateOf<String?>(null) }; var copied by remember { mutableStateOf(false) }
    val first = remember { FocusRequester() }
    fun save(): Boolean {
        val new = label.trim()
        if (new.isEmpty()) { problem = "Enter a label."; return false }
        return new == was || app.save { Vault.update { s -> s.copy(keys = s.keys.map { if (it.id == k.id) it.copy(label = new) else it }) } }
    }
    val done = { if (save()) onClose() }
    Modal("${keyType(k.type)} key", onClose, 520.dp, done, first, buttons = {
        TextBtn("Delete", color = Ui.danger, size = 13.sp, onClick = delete); Spacer(Modifier.weight(1f)); Btn("Done", kind = Kind.PRIMARY, onClick = done)
    }) {
        Field(label, { label = it; problem = null }, "Label", problem = problem, focus = first, onEnter = done)
        if (lost != null) Problem("$lost. Import it here, or sync with the device that has it.")
        Column {
            Label("Public key")
            Box(Modifier.fillMaxWidth().clip(R8).background(Ui.page).border(1.dp, Ui.line, R8).padding(12.dp)) { SelectionContainer { Txt(k.publicKey, size = 12.sp, mono = true, lineHeight = 18.sp) } }
            Hint("A server lets you in with this key once this text is in its ~/.ssh/authorized_keys file.", Modifier.padding(top = 6.dp), 12.sp)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Btn(if (copied) "Copied" else "Copy public key", icon = if (copied) Icon.CHECK else Icon.COPY) { copy(k.publicKey) { copied = true } }
            Btn("Add to a server", icon = Icon.UP) { if (save()) { onClose(); app.installing = null to (Vault.key(k.id) ?: k) } }
        }
    }
}

/** Calls [onClose] with the id of the new key, or null. */
@Composable private fun NewKey(app: App, onClose: (String?) -> Unit) {
    var label by remember { mutableStateOf("netssh-key") }; var problem by remember { mutableStateOf<String?>(null) }; var busy by remember { mutableStateOf(false) }
    val first = remember { FocusRequester() }; val scope = rememberCoroutineScope()
    fun make() {
        val name = label.trim()
        if (busy) return
        if (name.isEmpty()) { problem = "Enter a label."; return }
        busy = true
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { KeyGen.ed25519(name) } }; busy = false
            r.onFailure { problem = "The key could not be made. ${it.message ?: ""}".trim() }.onSuccess { g ->
                val k = SshKey(label = name, type = "ED25519", publicKey = g.publicKey)
                if (add(app, k, g.privatePem, null)) onClose(k.id)
            }
        }
    }
    Modal("New key", { onClose(null) }, onEnter = ::make, focus = first, buttons = { Btn("Cancel") { onClose(null) }; Btn("Make key", kind = Kind.PRIMARY, enabled = !busy, onClick = ::make) }) {
        Hint("Makes an Ed25519 key. The private key stays encrypted on this PC. The public key goes to your servers.")
        Field(label, { label = it; problem = null }, "Label", problem = problem, focus = first, onEnter = ::make)
    }
}

/** The private key first: a key without it would be of no use. */
private fun add(app: App, k: SshKey, privateKey: String, passphrase: String?) = app.save {
    Secrets.setAll(mapOf(k.secretAccount to privateKey, k.passphraseAccount to passphrase)); Vault.update { it.copy(keys = it.keys + k) }
}

@Composable private fun ImportKey(app: App, choose: ((File) -> Unit) -> Unit, onClose: () -> Unit) {
    var label by remember { mutableStateOf("") }; var text by remember { mutableStateOf("") }; var passphrase by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }; var passphraseProblem by remember { mutableStateOf<String?>(null) }; var busy by remember { mutableStateOf(false) }
    val first = remember { FocusRequester() }; val second = remember { FocusRequester() }; val scope = rememberCoroutineScope()

    fun open(f: File) { busy = true; scope.launch {
        val r = withContext(Dispatchers.IO) { runCatching { readKeyFile(f) } }; busy = false; passphraseProblem = null
        r.onSuccess { text = it; problem = null; if (label.isBlank()) label = f.name }.onFailure { problem = (it as? SshError)?.message ?: "The file could not be opened." }
    } }
    fun save() {
        if (busy) return
        val key = text; val name = label.trim().ifEmpty { "key" }; val pass = passphrase
        busy = true; problem = null; passphraseProblem = null
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { KeyGen.importKey(key, pass, name) } }; busy = false
            // What comes back is in a format that the phones can read too: they get the same text through sync.
            r.onSuccess { found ->
                val same = Vault.s.keys.firstOrNull { keyPart(it.publicKey) == keyPart(found.publicKey) }
                if (same == null) { if (add(app, SshKey(label = name, type = keyType(found.type), publicKey = found.publicKey), found.privateKey, found.passphrase)) onClose() }
                else if (Secrets.get(same.secretAccount) != null) problem = "This key is already in your keychain, as ${same.label}."
                // The key came without its private part, for example from an older phone app: this completes it.
                else if (app.save { Secrets.setAll(mapOf(same.secretAccount to found.privateKey, same.passphraseAccount to found.passphrase)) }) onClose()
            }.onFailure { e ->
                if (e is KeyGen.PassphraseNeeded) passphraseProblem = e.message else problem = (e as? SshError)?.message ?: "This key could not be read."
            }
        }
    }
    LaunchedEffect(passphraseProblem) { if (passphraseProblem != null) second.requestFocus() }
    Modal("Import key", onClose, 640.dp, ::save, first, buttons = { Btn("Cancel", onClick = onClose); Btn(if (busy) "Checking…" else "Import", kind = Kind.PRIMARY, enabled = !busy, onClick = ::save) }) {
        Field(label, { label = it }, "Label", placeholder = "key", focus = first, onEnter = ::save)
        Column {
            Field(text, { text = it; problem = null }, "Private key", placeholder = "-----BEGIN OPENSSH PRIVATE KEY-----", mono = true, rows = 7, problem = problem)
            Row(Modifier.padding(top = 10.dp), Arrangement.spacedBy(12.dp), androidx.compose.ui.Alignment.CenterVertically) {
                Btn("Choose file...", icon = Icon.FOLDER, enabled = !busy) { choose(::open) }; Hint("Paste the key or choose its file. OpenSSH, PEM and PuTTY keys work.", size = 12.sp)
            }
        }
        Field(passphrase, { passphrase = it; passphraseProblem = null }, "Passphrase", placeholder = "Only if the key has one", password = true, problem = passphraseProblem, focus = second, onEnter = ::save)
    }
}

internal fun readKeyFile(f: File): String {
    if (f.length() > 64 * 1024) throw SshError("This file is too big to be a private key.")
    return f.readText().also { if ('\u0000' in it) throw SshError("This file is not a private key.") }
}

/** The system's own dialog. It waits with its own event loop, so it opens after the click has been handled. */
private fun chooseKeyFile(then: (File) -> Unit) = SwingUtilities.invokeLater {
    val d = FileDialog(Frame.getFrames().firstOrNull { it.isShowing }, "Choose a private key", FileDialog.LOAD)
    File(System.getProperty("user.home"), ".ssh").let { if (it.isDirectory) d.directory = it.path }
    d.isVisible = true; val f = d.files.firstOrNull(); d.dispose(); if (f != null) then(f)
}
