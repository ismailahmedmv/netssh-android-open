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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.schmizz.sshj.sftp.OpenMode
import net.schmizz.sshj.sftp.RemoteResourceInfo
import net.schmizz.sshj.sftp.SFTPClient
import java.io.File
import java.util.EnumSet

@Composable fun SftpScreen(s: SshSession, onClose: () -> Unit) {
    val ctx = LocalContext.current; val scope = rememberCoroutineScope()
    var sftp by remember { mutableStateOf<SFTPClient?>(null) }
    var path by remember { mutableStateOf("") }
    var items by remember { mutableStateOf<List<RemoteResourceInfo>>(emptyList()) }
    var busy by remember { mutableStateOf(true) }; var error by remember { mutableStateOf<String?>(null) }
    var menuFor by remember { mutableStateOf<RemoteResourceInfo?>(null) }
    var prompt by remember { mutableStateOf<Pair<String, (String) -> Unit>?>(null) }
    var ask by remember { mutableStateOf<DeleteQuestion?>(null) }
    fun io(block: suspend () -> Unit) = scope.launch { busy = true; error = null; runCatching { block() }.onFailure { error = it.message ?: it.toString() }; busy = false }
    fun load(p: String) = io { val c = sftp ?: return@io
        val (rp, list) = withContext(Dispatchers.IO) { val r = c.canonicalize(p); r to c.ls(r).filter { it.name != "." && it.name != ".." }.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() })) }
        path = rp; items = list }
    LaunchedEffect(Unit) { io { sftp = withContext(Dispatchers.IO) { s.openSftp() } }.join(); load(".") }
    DisposableEffect(Unit) { onDispose { val c = sftp; Thread { runCatching { c?.close() } }.start() } }
    fun close() { onClose() }
    BackHandler { if (path != "/" && path.isNotEmpty()) load(path.substringBeforeLast('/', "").ifEmpty { "/" }) else close() }
    val upload = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) io { val c = sftp!!
            val name = ctx.contentResolver.query(uri, null, null, null, null)?.use { cur -> cur.moveToFirst(); cur.getString(cur.getColumnIndexOrThrow(android.provider.OpenableColumns.DISPLAY_NAME)) } ?: "upload"
            withContext(Dispatchers.IO) { ctx.contentResolver.openInputStream(uri)!!.use { input ->
                c.open("$path/$name", EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.TRUNC)).use { rf -> rf.RemoteFileOutputStream(0, 16).use { input.copyTo(it, 32768) } } } }
            load(path) }
    }
    fun download(f: RemoteResourceInfo) = io { val c = sftp!!
        val dir = File(ctx.cacheDir, "sftp").apply { mkdirs() }; val out = File(dir, f.name)
        withContext(Dispatchers.IO) { c.open(f.path).use { rf -> rf.RemoteFileInputStream().use { inp -> out.outputStream().use { inp.copyTo(it, 32768) } } } }
        val uri = FileProvider.getUriForFile(ctx, "com.picad.netssh.files", out)
        ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("*/*").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), f.name))
    }
    Scaffold(containerColor = Navy, topBar = { TopTitle("SFTP", ::close) {
        IconButton({ upload.launch(arrayOf("*/*")) }) { Icon(Icons.Default.Upload, "Upload") }
        IconButton({ prompt = "New folder" to { n -> io { withContext(Dispatchers.IO) { sftp!!.mkdir("$path/$n") }; load(path) } } }) { Icon(Icons.Default.CreateNewFolder, "New folder") }
        IconButton({ load(path) }) { Icon(Icons.Default.Refresh, "Refresh") } } }) { pad ->
        Column(Modifier.padding(pad)) {
            Text(path, color = Cyan, fontFamily = FontFamily.Monospace, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            error?.let { Text(it, color = Color(0xFFFF6B6B), modifier = Modifier.padding(16.dp)) }
            LazyColumn {
                if (path != "/") item { Row2("..", "Parent folder", { Icon(Icons.Default.DriveFolderUpload, null, tint = Color.Gray) }) { load(path.substringBeforeLast('/', "").ifEmpty { "/" }) } }
                items(items, key = { it.path }) { f ->
                    Box { Row2(f.name, if (f.isDirectory) "Folder" else humanSize(f.attributes.size), {
                            Icon(if (f.isDirectory) Icons.Default.Folder else Icons.Default.Description, null, tint = if (f.isDirectory) Cyan else Color.Gray) },
                            { IconButton({ menuFor = f }) { Icon(Icons.Default.MoreVert, "More", tint = Color.Gray) } }) { if (f.isDirectory) load(f.path) else download(f) }
                        DropdownMenu(menuFor == f, { menuFor = null }) {
                            if (!f.isDirectory) DropdownMenuItem({ Text("Download / Share") }, { menuFor = null; download(f) })
                            DropdownMenuItem({ Text("Rename") }, { menuFor = null; prompt = "Rename" to { n -> io { withContext(Dispatchers.IO) { sftp!!.rename(f.path, "$path/$n") }; load(path) } } })
                            DropdownMenuItem({ Text("Delete") }, { menuFor = null
                                ask = DeleteQuestion("Delete “${f.name}” from ${s.host.title}?", "The ${if (f.isDirectory) "folder" else "file"} is deleted on the server right away. This can't be undone.") {
                                    io { withContext(Dispatchers.IO) { if (f.isDirectory) sftp!!.rmdir(f.path) else sftp!!.rm(f.path) }; load(path) } } })
                        } }
                }
            }
        }
    }
    DeleteDialog(ask) { ask = null }
    prompt?.let { (t, ok) -> TextPrompt(t, "Name", "", { prompt = null }) { n -> prompt = null; ok(n) } }
}

fun humanSize(b: Long): String = when { b < 1024 -> "$b B"; b < 1 shl 20 -> "%.1f KB".format(b / 1024.0); b < 1 shl 30 -> "%.1f MB".format(b / 1048576.0); else -> "%.1f GB".format(b / 1073741824.0) }
