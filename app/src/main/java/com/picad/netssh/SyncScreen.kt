package com.picad.netssh

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// Sync v2 screen on Android: Off or Google Drive (iCloud is only on Apple devices).

@Composable fun SyncScreen(onBack: () -> Unit) {
    BackHandler { onBack() }
    val ctx = LocalContext.current
    val c = SyncCenter
    val busy = c.busy.value; val need = c.need.value
    var passDlg by remember { mutableStateOf(false) }
    var confirmForget by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        val err = GoogleDrive.finish(ctx, res.data)
        if (err != null) c.status.value = err else { c.status.value = "Google Drive connected."; c.googleChanged() }
    }
    // Google can take a while to answer. Asking for access after the screen is gone would crash the app.
    var here by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { here = false } }
    fun connect() {
        val act = ctx as? Activity ?: return
        GoogleDrive.connect(act, { err -> if (err != null) c.status.value = err else { c.status.value = "Google Drive connected."; c.googleChanged() } }) { sender ->
            if (here) launcher.launch(IntentSenderRequest.Builder(sender).build())
        }
    }

    Scaffold(containerColor = Navy, topBar = { TopTitle("Sync", onBack) }) { pad ->
        Column(Modifier.padding(pad).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.height(12.dp))
            Icon(Icons.Default.CloudSync, null, tint = Accent, modifier = Modifier.size(52.dp))
            Text("Sync", color = Ink, fontSize = 26.sp, fontWeight = FontWeight.Bold)
            Text("Keep hosts, keys, snippets, port forwards and settings the same on all your devices. Your vault is encrypted on this phone before it's stored in your own Google Drive.",
                color = Muted, fontSize = 14.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(vertical = 8.dp))

            Label("SYNC WITH")
            Column(Modifier.fillMaxWidth().card()) {
                Choice(Icons.Default.PhoneAndroid, "Off", "Everything stays on this phone.", c.provider.value == "off") { c.setProvider("off") }
                Choice(Icons.Default.Cloud, "Google Drive", "Every device: Android, iPhone, iPad, Mac and Windows.", c.provider.value == "gdrive") { c.setProvider("gdrive") }
            }
            Text("iCloud sync is only on Apple devices. To sync this phone with an iPhone or Mac, pick Google Drive there too.", color = Muted, fontSize = 12.sp,
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp))

            if (c.provider.value == "gdrive") {
                Spacer(Modifier.height(12.dp))
                if (c.googleConnected.value) {
                    Row(Modifier.fillMaxWidth().card().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.CheckCircle, null, tint = Color(0xFF34C759)); Spacer(Modifier.width(10.dp))
                        Text("Google Drive connected", color = Ink, modifier = Modifier.weight(1f))
                        TextButton({ c.disconnectGoogle() }, enabled = !busy) { Text("Disconnect", color = Danger) }
                    }
                } else AuthButton("Connect Google Drive", Icons.Default.Link, !busy, primary = true) { connect() }
                Text("NET SSH only gets a hidden folder of its own in your Drive. It can't see your other files.", color = Muted, fontSize = 12.sp,
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
            }

            if (c.ready) {
                Spacer(Modifier.height(12.dp))
                if (need != SyncCenter.Need.NONE) {
                    AuthButton(if (need == SyncCenter.Need.CREATE) "Create sync password" else "Enter sync password", Icons.Default.Key, !busy, primary = true) { passDlg = true }
                    Text(if (need == SyncCenter.Need.CREATE) "This is the first device. The sync password encrypts your vault. You'll enter it once on each new device. It can't be recovered."
                         else "Enter the sync password you set on your other device.", color = Muted, fontSize = 13.sp, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                } else {
                    AuthButton("Sync now", Icons.Default.Sync, !busy, primary = true) { c.syncNow() }
                    Row(Modifier.fillMaxWidth().card().padding(horizontal = 14.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Sync automatically", color = Ink, modifier = Modifier.weight(1f))
                        Switch(c.auto.value, { c.setAuto(it) })
                    }
                    TextButton({ confirmForget = true }, enabled = !busy) { Text("Forget sync password on this phone", color = Danger) }
                }
                Text(c.lastSync.value?.let { "Last synced " + java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it)) } ?: "Not synced yet", color = Muted, fontSize = 13.sp)
            }
            if (busy) CircularProgressIndicator(Modifier.padding(12.dp))
            c.status.value.takeIf { it.isNotEmpty() }?.let { Text(it, color = Muted, textAlign = TextAlign.Center, modifier = Modifier.padding(12.dp)) }
            Row(Modifier.padding(vertical = 16.dp).fillMaxWidth().card().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                IconTile(Icons.Default.Shield, Accent); Spacer(Modifier.width(12.dp))
                Column { Text("End-to-end encrypted", color = Ink, fontWeight = FontWeight.SemiBold); Text("Google stores only scrambled data. Your hosts, keys and passwords are readable only on your devices.", color = Muted, fontSize = 13.sp) }
            }
        }
    }
    if (passDlg) {
        val create = need == SyncCenter.Need.CREATE
        var p1 by remember { mutableStateOf("") }; var p2 by remember { mutableStateOf("") }
        AlertDialog({ passDlg = false }, title = { Text(if (create) "Create sync password" else "Enter sync password") }, text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(p1, { p1 = it }, label = { Text(if (create) "Sync password (min 8)" else "Sync password") }, singleLine = true, visualTransformation = PasswordVisualTransformation())
            if (create) OutlinedTextField(p2, { p2 = it }, label = { Text("Repeat") }, singleLine = true, visualTransformation = PasswordVisualTransformation()) } },
            confirmButton = { TextButton({ passDlg = false; c.submitPassword(p1) }, enabled = if (create) p1.length >= 8 && p1 == p2 else p1.isNotEmpty()) { Text(if (create) "Create" else "Unlock") } },
            dismissButton = { TextButton({ passDlg = false }) { Text("Cancel") } })
    }
    if (confirmForget) AlertDialog({ confirmForget = false }, title = { Text("Forget the sync password?") },
        text = { Text("Sync stops on this phone until you enter it again. Nothing is deleted.") },
        confirmButton = { TextButton({ confirmForget = false; c.forgetKey() }) { Text("Forget", color = Danger) } },
        dismissButton = { TextButton({ confirmForget = false }) { Text("Cancel") } })
}

@Composable private fun Label(t: String) = Text(t, color = Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 6.dp))

@Composable private fun Choice(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, detail: String, selected: Boolean, pick: () -> Unit) =
    Row(Modifier.fillMaxWidth().clickable(onClick = pick).padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = Accent); Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) { Text(title, color = Ink, fontWeight = FontWeight.SemiBold); Text(detail, color = Muted, fontSize = 13.sp) }
        RadioButton(selected, pick)
    }

/** Shown over the whole app when a sync stopped before deleting most of the vault. */
@Composable fun SyncDeleteQuestion() {
    val q = SyncCenter.confirmDelete.value ?: return
    val (n, total) = q
    AlertDialog({ /* stays until the user picks one */ },
        title = { Text("This sync would delete $n of your $total items") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("They would be deleted on all your devices. This usually means this device lost its data, not that you deleted them.")
            Spacer(Modifier.height(6.dp))
            Button({ SyncCenter.keepVault() }, Modifier.fillMaxWidth().heightIn(min = 44.dp)) { Text("Keep my vault", fontWeight = FontWeight.SemiBold) }
            OutlinedButton({ SyncCenter.confirmDeletes() }, Modifier.fillMaxWidth().heightIn(min = 44.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, Danger)) { Text("Delete them everywhere", color = Danger, fontWeight = FontWeight.SemiBold) }
        } },
        confirmButton = {})
}
