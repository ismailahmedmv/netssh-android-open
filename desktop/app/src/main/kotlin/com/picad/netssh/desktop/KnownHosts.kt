package com.picad.netssh.desktop

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.picad.netssh.*

@Composable fun KnownHostsPage(app: App) {
    val known = Vault.state.collectAsState().value.knownHosts; var removing by remember { mutableStateOf<KnownHost?>(null) }
    Column(Modifier.fillMaxSize(), Arrangement.spacedBy(18.dp)) {
        PageTitle("Known Hosts")
        if (known.isEmpty()) Empty("No known hosts yet", "Hosts you trust are listed here.")
        else ListCard(Modifier.weight(1f, false)) {
            itemsIndexed(known) { i, k ->
                ListRow(k.host, "${k.type} ${k.fingerprint}", Icon.SHIELD, menu = listOf(MenuItem("Remove", danger = true) { removing = k }), last = i == known.lastIndex) { Btn("Remove", height = 32.dp) { removing = k } }
            }
        }
    }
    removing?.let { k ->
        Confirm("Remove ${k.host}?", "The next time you connect to it, NET SSH asks you about its key again.", "Remove", true, onClose = { removing = null }) {
            app.save { Vault.update { s -> s.copy(knownHosts = s.knownHosts.filter { !it.host.equals(k.host, true) }) } }   // the login ignores upper and lower case too
        }
    }
}
