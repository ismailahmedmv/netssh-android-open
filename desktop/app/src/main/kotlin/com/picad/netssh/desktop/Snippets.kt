package com.picad.netssh.desktop

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.unit.dp
import com.picad.netssh.*

@Composable fun SnippetsPage(app: App) {
    val v by Vault.state.collectAsState()
    var editing by remember { mutableStateOf<Snippet?>(null) }; var deleting by remember { mutableStateOf<Snippet?>(null) }
    Column(Modifier.fillMaxSize(), Arrangement.spacedBy(18.dp)) {
        PageTitle("Snippets") { Btn("New Snippet", kind = Kind.PRIMARY, icon = Icon.PLUS) { editing = Snippet(name = "", script = "") } }
        if (v.snippets.isEmpty()) Empty("No snippets yet", "Save commands you run often and run them with one click.")
        else ListCard(Modifier.weight(1f, false)) {
            itemsIndexed(v.snippets, { _, s -> s.id }) { i, s ->
                ListRow(s.name, s.script.trim().lineSequence().first(), Icon.CODE, { editing = s }, listOf(MenuItem("Edit") { editing = s }, MenuItem("Delete", danger = true) { deleting = s }), i == v.snippets.lastIndex) {
                    Btn("Edit", height = 32.dp) { editing = s }; IconBtn(Icon.TRASH, "Delete ${s.name}") { deleting = s }
                }
            }
        }
    }
    editing?.let { s -> SnippetEditor(app, s) { editing = null } }
    deleting?.let { s ->
        val users = v.hosts.filter { it.startupSnippetId == s.id }.map { it.title }
        Confirm("Delete ${s.name}?", if (users.isEmpty()) "This can't be undone." else "It runs when you connect to ${inWords(users)}. That will stop. This can't be undone.", "Delete", true, onClose = { deleting = null }) {
            app.save { Vault.update { x -> x.copy(snippets = x.snippets.filter { it.id != s.id }, hosts = x.hosts.map { if (it.startupSnippetId == s.id) it.copy(startupSnippetId = null) else it }, deleted = x.deleted + s.id) } }
        }
    }
}

@Composable private fun SnippetEditor(app: App, s: Snippet, onClose: () -> Unit) {
    var name by remember { mutableStateOf(s.name) }; var script by remember { mutableStateOf(s.script) }; var tried by remember { mutableStateOf(false) }; val first = remember { FocusRequester() }
    val ok = {
        tried = true
        // A space before a command can be meant: it keeps the command out of the shell's history.
        val n = s.copy(name = name.trim(), script = script.replace("\r\n", "\n").trimEnd())
        if (n.name.isNotEmpty() && n.script.isNotEmpty() && app.save { Vault.update { x -> x.copy(snippets = if (x.snippets.any { it.id == n.id }) x.snippets.map { if (it.id == n.id) n else it } else x.snippets + n) } }) onClose()
    }
    Modal(if (s.name.isEmpty()) "New snippet" else "Edit snippet", onClose, 520.dp, ok, first, buttons = { Btn("Cancel", onClick = onClose); Btn("Save", kind = Kind.PRIMARY, onClick = ok) }) {
        Field(name, { name = it }, "Name", problem = "Enter a name.".takeIf { tried && name.isBlank() }, focus = first, onEnter = ok)
        Column {
            Field(script, { script = it }, "Command", mono = true, rows = 6, problem = "Enter a command.".takeIf { tried && script.isBlank() })
            Hint("Use {{NAME}} to be asked for a value when it runs.", Modifier.padding(top = 6.dp))
        }
    }
}
