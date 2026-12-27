package com.picad.netssh.desktop

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.sp
import com.picad.netssh.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TITLE = "Add SSH key to server"

/** Logs in once and adds a public key to the server. [host] and [key] are chosen at the start. Tests replace [install]. */
@Composable fun InstallKeyDialog(app: App, host: Host?, key: SshKey?, install: (Host, String, String, SshKey) -> KeyInstaller.Installed = KeyInstaller::install, onClose: () -> Unit) {
    val v = Vault.state.collectAsState().value
    if (v.keys.isEmpty() || v.hosts.isEmpty()) {
        val page = if (v.keys.isEmpty()) Page.KEYS else Page.HOSTS; val go = { onClose(); app.show(page) }
        return Modal(TITLE, onClose, onEnter = go, buttons = { Btn("Cancel", onClick = onClose); Btn("Open ${page.title}", kind = Kind.PRIMARY, onClick = go) }) {
            Hint(if (page == Page.KEYS) "You have no SSH keys yet. Make one in Keychain first, then add it to the server." else "You have no hosts yet. Save the server as a host first, then add the key to it.")
        }
    }
    var keyId by remember { mutableStateOf((key ?: v.keys.first()).id) }; val k = v.keys.firstOrNull { it.id == keyId } ?: v.keys.first()
    var hostId by remember { mutableStateOf((host ?: v.hosts.first()).id) }; val h = v.hosts.firstOrNull { it.id == hostId } ?: v.hosts.first()
    var user by remember(h.id) { mutableStateOf(h.username) }; var password by remember(h.id) { mutableStateOf("") }; var use by remember { mutableStateOf(true) }
    val hasKey = v.keys.any { it.id == h.keyId }; val saved = remember(h.id) { !Secrets.get(h.passwordAccount).isNullOrEmpty() }; val unreadable = remember(h.id) { Secrets.unreadable(h.passwordAccount) }
    var busy by remember { mutableStateOf(false) }; var done by remember { mutableStateOf<KeyInstaller.Installed?>(null) }; var problem by remember { mutableStateOf<String?>(null) }; var noUser by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope(); val first = remember { FocusRequester() }; val last = remember { FocusRequester() }
    fun close() { if (!busy) onClose() }
    fun go() {
        if (busy) return
        if (done != null) return onClose()
        val name = user.trim(); noUser = name.isEmpty(); if (noUser) return
        busy = true; problem = null
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { install(h, name, password, k) } }
            // Saved before the message shows, so that "Key added." is only there once the host has the key too.
            // Only a key that is known to work, or the host could no longer be reached. The host as it is now: sync may have changed it meanwhile.
            if (use && result.getOrNull()?.verified == true) app.save { Vault.update { s -> s.copy(hosts = s.hosts.map { if (it.id == h.id) it.copy(keyId = k.id, username = name) else it }) } }
            busy = false
            result.onFailure { problem = it.message ?: "Something went wrong." }.onSuccess { done = it }
        }
    }
    val edit = !busy && done == null
    Modal(TITLE, ::close, onEnter = ::go, focus = first, buttons = {
        if (done != null) Btn("Done", Modifier.focusRequester(last), Kind.PRIMARY, onClick = onClose)
        else { Btn("Cancel", enabled = !busy, onClick = ::close); Btn(if (busy) "Adding key…" else "Add key", kind = Kind.PRIMARY, enabled = !busy, onClick = ::go) }
    }) {
        LaunchedEffect(busy, done) { if (!busy) (if (done == null) first else last).requestFocus() }   // the fields lose the keyboard while they are off
        Hint("NET SSH logs in once, with the password or the key the host uses now, and adds the public key to ~/.ssh/authorized_keys. After that you connect with the key, without a password.")
        Picker(k.id, v.keys.map { it.id to "${it.label} (${keyType(it.type)})" }, "Key", enabled = edit) { keyId = it }
        Picker(h.id, v.hosts.map { it.id to it.title }, "Server", enabled = edit) { hostId = it }
        Field(user, { user = it; noUser = false }, "Username", problem = if (noUser) "Enter the username." else null, enabled = edit, onEnter = ::go)
        Field(password, { password = it }, "Server password", password = true, placeholder = if (hasKey) "Using the host's key" else if (saved) "Using the saved password" else "",
            problem = if (unreadable && !hasKey && password.isEmpty()) UNREADABLE else null, enabled = edit, focus = first, onEnter = ::go)
        Check("Use this key for the host from now on", use, edit) { use = it }
        done?.let { Txt(if (it.verified || !use) it.message else "${it.message} The host keeps the login it has now.", color = if (it.verified) Ui.good else Ui.body, lineHeight = 20.sp) }; problem?.let { Problem(it) }
    }
}
