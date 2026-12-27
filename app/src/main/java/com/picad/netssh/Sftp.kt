package com.picad.netssh

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable fun SftpScreen(s: SshSession, onClose: () -> Unit) {
    val ctx = LocalContext.current; val scope = rememberCoroutineScope()
    var sftp by remember { mutableStateOf<SftpFiles?>(null) }
    var path by remember { mutableStateOf("") }
    var items by remember { mutableStateOf<List<RemoteFile>>(emptyList()) }
    var running by remember { mutableIntStateOf(0) }; var error by remember { mutableStateOf<String?>(null) }   // several things can run at the same time
    var menuFor by remember { mutableStateOf<RemoteFile?>(null) }
    var prompt by remember { mutableStateOf<Triple<String, String, (String) -> Unit>?>(null) }
    var ask by remember { mutableStateOf<DeleteQuestion?>(null) }
    /** Runs [block] off the main thread, then [then] with its result. */
    fun <T> io(block: (SftpFiles) -> T, then: (T) -> Unit = {}) = scope.launch {
        val c = sftp ?: return@launch
        running++; error = null
        try { then(withContext(Dispatchers.IO) { block(c) }) } catch (e: CancellationException) { throw e } catch (e: Exception) { error = friendlySshError(e) } finally { running-- }
    }
    fun load(p: String) = io({ c -> val full = c.canonical(p); full to c.list(full) }) { (full, list) -> path = full; items = list }
    /** Changes something in the folder that is open, then shows the folder again. */
    fun change(block: (SftpFiles) -> Unit) { val dir = path; io({ block(it); it.list(dir) }) { if (path == dir) items = it } }
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { downloads(ctx).deleteRecursively() } }   // earlier downloads have been shared by now
    LaunchedEffect(s.connections.intValue) {   // again after a reconnect
        running++
        try { sftp?.let { old -> withContext(Dispatchers.IO) { old.close() } }; sftp = withContext(Dispatchers.IO) { SftpFiles.open(s) }; error = null }
        catch (e: CancellationException) { throw e } catch (e: Exception) { error = friendlySshError(e); return@LaunchedEffect } finally { running-- }
        load(path.ifEmpty { "." })
    }
    DisposableEffect(Unit) { onDispose { val c = sftp; Thread { c?.close() }.start() } }
    fun close() { onClose() }
    BackHandler { if (path != "/" && path.isNotEmpty()) load(SftpFiles.parent(path)) else close() }
    val upload = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            val name = runCatching { ctx.contentResolver.query(uri, null, null, null, null)?.use { cur -> cur.moveToFirst(); cur.getString(cur.getColumnIndexOrThrow(android.provider.OpenableColumns.DISPLAY_NAME)) } }.getOrNull()
                ?.replace('/', '_') ?: "upload"
            val dir = path
            fun send() = change { c -> c.upload({ ctx.contentResolver.openInputStream(uri) ?: throw SshError("Could not read $name.") }, 0, SftpFiles.join(dir, name)) }
            if (items.any { it.name == name }) ask = DeleteQuestion("Replace “$name”?", "There is already a file with this name in this folder on ${s.host.title}. This can't be undone.", "Replace") { send() } else send()
        }
    }
    fun download(f: RemoteFile) = io({ c ->
        // Never a path made of the server's text: a file name with folders in it could overwrite the app's own files.
        val out = File(downloads(ctx), "${newId()}/${SftpFiles.localName(f.name)}").apply { parentFile!!.mkdirs() }
        c.download(f.path, out); out
    }) { out ->
        val uri = FileProvider.getUriForFile(ctx, "com.picad.netssh.files", out)
        ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("*/*").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), f.name))
    }
    Scaffold(containerColor = Navy, topBar = { TopTitle("SFTP", ::close) {
        IconButton({ upload.launch(arrayOf("*/*")) }) { Icon(Icons.Default.Upload, "Upload") }
        IconButton({ val dir = path; prompt = Triple("New folder", "") { n -> change { it.mkdir(SftpFiles.join(dir, n)) } } }) { Icon(Icons.Default.CreateNewFolder, "New folder") }
        IconButton({ load(path) }) { Icon(Icons.Default.Refresh, "Refresh") } } }) { pad ->
        Column(Modifier.padding(pad)) {
            Text(path, color = Cyan, fontFamily = FontFamily.Monospace, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            if (running > 0) LinearProgressIndicator(Modifier.fillMaxWidth())
            error?.let { Text(it, color = Danger, modifier = Modifier.padding(16.dp)) }
            LazyColumn {
                if (path != "/") item { Row2("..", "Parent folder", { Icon(Icons.Default.DriveFolderUpload, null, tint = Color.Gray) }) { load(SftpFiles.parent(path)) } }
                items(items, key = { it.path }) { f ->
                    Box { Row2(f.name, if (f.isDirectory) "Folder" else humanSize(f.size), {
                            Icon(if (f.isDirectory) Icons.Default.Folder else Icons.Default.Description, null, tint = if (f.isDirectory) Cyan else Color.Gray) },
                            { IconButton({ menuFor = f }) { Icon(Icons.Default.MoreVert, "More", tint = Color.Gray) } }) { if (f.isDirectory) load(f.path) else download(f) }
                        DropdownMenu(menuFor == f, { menuFor = null }) {
                            if (!f.isDirectory) DropdownMenuItem({ Text("Download / Share") }, { menuFor = null; download(f) })
                            DropdownMenuItem({ Text("Rename") }, { menuFor = null; val dir = path; prompt = Triple("Rename", f.name) { n -> change { it.rename(f.path, SftpFiles.join(dir, n)) } } })
                            DropdownMenuItem({ Text("Delete") }, { menuFor = null
                                ask = DeleteQuestion("Delete “${f.name}” from ${s.host.title}?", "The ${if (f.isLink) "link" else if (f.isDirectory) "folder" else "file"} is deleted on the server right away. This can't be undone.") {
                                    change { it.delete(f) } } })
                        } }
                }
            }
        }
    }
    DeleteDialog(ask) { ask = null }
    prompt?.let { (t, old, ok) -> TextPrompt(t, "Name", old, { prompt = null }) { n -> prompt = null; ok(n) } }
}

private fun downloads(ctx: android.content.Context) = File(ctx.cacheDir, "sftp")

fun humanSize(b: Long): String = when { b < 1024 -> "$b B"; b < 1 shl 20 -> "%.1f KB".format(b / 1024.0); b < 1 shl 30 -> "%.1f MB".format(b / 1048576.0); else -> "%.1f GB".format(b / 1073741824.0) }
