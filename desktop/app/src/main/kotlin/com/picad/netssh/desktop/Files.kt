package com.picad.netssh.desktop

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.picad.netssh.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import net.schmizz.sshj.common.SSHException
import net.schmizz.sshj.sftp.Response.StatusCode
import net.schmizz.sshj.sftp.SFTPException
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import javax.swing.SwingUtilities
import kotlin.concurrent.thread

fun humanSize(b: Long): String = when { b < 1024 -> "$b B"; b < 1 shl 20 -> "%.1f KB".format(b / 1024.0); b < 1 shl 30 -> "%.1f MB".format(b / 1048576.0); else -> "%.1f GB".format(b / 1073741824.0) }

/** A name from the server, safe to show: control characters, and the ones that turn the direction of the text around ("exe.txt" for "txt.exe"), become "?". */
fun shown(name: String) = name.map { if (it.isISOControl() || it in "\u2028\u2029\u200E\u200F\u061C" || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069') '?' else it }.joinToString("")
/** The same for use inside a sentence. */
internal fun short(name: String) = shown(name).let { if (it.length > 60) it.take(40) + "…" + it.takeLast(15) else it }

/** One upload or download. */
class Transfer(val name: String, val local: File, val remote: String, val upload: Boolean, replaces: Boolean = false) {
    /** An upload over a file that is already on the server. */
    var replaces by mutableStateOf(replaces); internal set
    var done by mutableStateOf(0L); internal set
    var total by mutableStateOf(0L); internal set
    val percent get() = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else 0
    internal val stop = MutableStateFlow(false)
}
/** How a transfer ended. */
class Outcome(val text: String, val bad: Boolean)
/** Files to upload into [dir] that are already there ([old]), and the ones that are not. */
class Replacing(val dir: String, val old: List<File>, val new: List<File>)

/** The files of one connection: a folder, and transfers one after another. Use it on the UI thread; the work is done on others. */
class Files(private val session: SshSession) {
    /** "" until the home folder is open. */
    var path by mutableStateOf(""); private set
    var items by mutableStateOf<List<RemoteFile>>(emptyList()); private set
    /** A folder is being opened. The old list stays until then. */
    var loading by mutableStateOf(false); private set
    var problem by mutableStateOf<String?>(null); private set
    /** The first one is running, the others wait. */
    val transfers = mutableStateListOf<Transfer>()
    val results = mutableStateListOf<Outcome>()
    /** Waits for [answer]. */
    var question by mutableStateOf<Replacing?>(null); private set
    /** Looking for files with the same names, before an upload. */
    var checking by mutableStateOf(false); private set

    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val lock = Any(); private var sftp: SftpFiles? = null; private var closed = false
    private suspend fun <T> server(f: (SftpFiles) -> T): Result<T> = withContext(Dispatchers.IO) { runCatching {
        f(synchronized(lock) { if (closed) throw SshError("Not connected."); sftp ?: SftpFiles.open(session).also { sftp = it } })
    } }
    private fun say(e: Throwable) = shown(friendlySshError(e))

    // ---- Folders

    private var asked = 0; private var moved = 0; private var newest = 0; private var going: String? = null

    /** Null is the home folder. */
    fun open(dir: String?) = load(dir, true)
    fun up() = open(SftpFiles.parent(path))
    fun refresh() = open(path.ifEmpty { null })

    /** [move]: the user goes to [dir]. Else the list of the open folder is only brought up to date. Answers can come in any order, so an old one must not win. */
    private fun load(dir: String?, move: Boolean) {
        val n = ++asked
        if (move) { moved = n; going = dir; loading = true; problem = null }
        scope.launch {
            val r = server { s -> s.canonical(dir ?: ".").let { it to s.list(it) } }
            if (move) { if (n != moved) return@launch; loading = false } else if (dir != path || n < newest) return@launch
            r.onSuccess { (p, l) -> newest = n; path = p; items = l.distinctBy { it.path } }.onFailure { problem = say(it) }
        }
    }
    private fun changed(dir: String) { if (loading && going == dir) load(dir, true) else if (dir == path) load(dir, false) }

    /** [done] gets null, or what went wrong. */
    private fun change(dir: String, done: (String?) -> Unit, f: (SftpFiles) -> Unit) { scope.launch { val r = server(f); done(r.exceptionOrNull()?.let(::say)); changed(dir) } }
    // Without this look, servers only say "failure" when the name is taken, and some replace the other file.
    private fun free(s: SftpFiles, dir: String, name: String) = SftpFiles.join(dir, name).also { if (s.exists(it)) throw SshError("\"${short(name)}\" already exists in this folder.") }

    fun newFolder(name: String, done: (String?) -> Unit) { val dir = path; change(dir, done) { it.mkdir(free(it, dir, name)) } }
    fun rename(f: RemoteFile, name: String, done: (String?) -> Unit) {
        val dir = SftpFiles.parent(f.path)
        if (name == f.name) done(null) else change(dir, done) { it.rename(f.path, if (name.equals(f.name, true)) SftpFiles.join(dir, name) else free(it, dir, name)) }
    }
    fun delete(f: RemoteFile) { problem = null; change(SftpFiles.parent(f.path), { problem = it }) { it.delete(f) } }

    // ---- Transfers

    /** Uploads into the open folder. Asks first, with [question], when files with these names are there: core writes over them in place. */
    fun upload(files: List<File>) {
        val dir = path; if (files.isEmpty() || dir.isEmpty() || checking || question != null) return
        checking = true
        scope.launch {
            val r = server { s ->
                val here = s.list(dir).associate { it.name to it.isDirectory }
                val (folders, rest) = files.partition { here[it.name] == true }
                // exists() also finds "A.TXT" for "a.txt" where the server doesn't tell them apart.
                folders to rest.partition { it.name in here || s.exists(SftpFiles.join(dir, it.name)) }
            }
            checking = false
            r.onFailure { results += Outcome(say(it), true) }.onSuccess { (folders, rest) ->
                folders.forEach { results += Outcome("Could not upload ${short(it.name)}: the server has a folder with this name.", true) }
                Replacing(dir, rest.first, rest.second).let { if (it.old.isEmpty()) add(it.new.map { f -> up(dir, f) }) else question = it }
            }
        }
    }
    /** Files that are not on the server yet are uploaded either way. */
    fun answer(replace: Boolean) { val q = question ?: return; question = null; add(q.new.map { up(q.dir, it) } + if (replace) q.old.map { up(q.dir, it, true) } else emptyList()) }
    private fun up(dir: String, f: File, replaces: Boolean = false) = Transfer(f.name, f, SftpFiles.join(dir, f.name), true, replaces)

    fun download(f: RemoteFile, to: File) = add(listOf(Transfer(f.name, to, f.path, false)))

    private fun add(more: List<Transfer>) {
        val idle = transfers.isEmpty() && more.isNotEmpty(); transfers += more
        if (idle) results.removeAll { !it.bad }
        if (idle) scope.launch { while (true) run(transfers.firstOrNull() ?: break) }
    }

    /** The running one stops soon after. Ask the user first when it [Transfer.replaces] a file. */
    fun cancel(t: Transfer) { if (t === transfers.firstOrNull()) t.stop.value = true else transfers.remove(t) }
    fun dropWaiting() { if (transfers.size > 1) transfers.removeRange(1, transfers.size) }

    private suspend fun run(t: Transfer) {
        var sending = false; var begun = false; val name = short(t.name)
        val r = server { s ->
            var last = System.nanoTime() - 1_000_000_000
            val progress = { done: Long, total: Long ->
                begun = true; val now = System.nanoTime()
                if (done == total || now - last > 100_000_000) { last = now; t.total = total; t.done = done }
            }
            if (!t.upload) return@server s.download(t.remote, t.local, { t.stop.value }, progress)
            // It may have waited for a while: look again, so nothing is replaced that the user wasn't asked about.
            val there = s.exists(t.remote)
            if (there && !t.replaces) throw SshError("Could not upload $name: a file with this name is on the server by now. Upload it again to replace it.")
            t.replaces = there
            if (t.stop.value) false else { sending = true; s.upload(t.local, t.remote, { t.stop.value }, progress) }
        }
        transfers.remove(t)
        val e = r.exceptionOrNull(); val cause = e?.cause
        // The server gave no answer: nobody knows how much of the file arrived, and a new file couldn't be removed again.
        val broken = cause is SSHException && (cause !is SFTPException || cause.statusCode == StatusCode.UNKNOWN)
        val cut = sending && r.getOrNull() != true && (broken || t.replaces && (e == null || begun))
        val why = if (e == null) "Upload of $name stopped." else shown(friendlySshError(e).replace(t.name, name))
        results.removeAll { !it.bad }
        results += when {
            r.getOrNull() == true -> Outcome(if (t.upload) "Uploaded $name." else "Downloaded $name.", false)
            cut -> Outcome("$why The file on the server may be cut short. Upload it again.", true)
            e == null -> Outcome(if (t.upload) "Upload of $name cancelled." else "Download of $name cancelled.", false)
            else -> Outcome(why, true)
        }
        if (e != null && session.status.value != SessionStatus.CONNECTED && transfers.isNotEmpty()) {
            results += Outcome(if (transfers.size == 1) "One more file was not transferred." else "${transfers.size} more files were not transferred.", true); transfers.clear()
        }
        if (t.upload) changed(SftpFiles.parent(t.remote))
    }

    /** What closing the tab would break now, or null. The connection ends at once, so even a new file can't be removed from the server. */
    val closingWarning: String? get() {
        val t = transfers.firstOrNull() ?: return null; val more = transfers.size - 1
        return short(t.name) + (if (!t.upload) " is still being downloaded. Closing stops that." else if (t.replaces) " is being replaced on the server. Closing now leaves the file there cut short."
            else " is still being uploaded. Closing now can leave a file on the server that is cut short.") + if (more == 0) "" else if (more == 1) " One more file is waiting." else " $more more files are waiting."
    }

    fun close() {
        transfers.forEach { it.stop.value = true }; scope.cancel()
        thread(isDaemon = true, name = "netssh-sftp-close") { synchronized(lock) { closed = true; sftp?.close() } }
    }
}

// ---- The panel

@Composable fun ColumnScope.FilesSide(app: App, t: Tab) {
    val status by t.session.status.collectAsState(); val error by t.session.error.collectAsState()
    LaunchedEffect(status) { if (status == SessionStatus.CONNECTED && t.files == null) t.files = Files(t.session).also { it.open(null) } }
    fun ask(title: String, mode: Int, set: FileDialog.() -> Unit): List<File> {
        val d = FileDialog(SwingUtilities.getWindowAncestor(app.deck.panel) as? Frame, title, mode)
        try { d.set(); d.isVisible = true; return d.files.toList() } finally { d.dispose() }
    }
    FilesView(t.files, status, error, { ask("Upload", FileDialog.LOAD) { isMultipleMode = true } }, { name -> ask("Download", FileDialog.SAVE) { file = name }.firstOrNull() })
}

@Composable private fun Foot(text: String) = Txt(text, size = 12.sp, color = Ui.Dark.muted, lineHeight = 18.sp)

/** [pickUploads] and [pickTarget], which gets the name to propose, open the system's file window and wait for it. */
@Composable internal fun ColumnScope.FilesView(f: Files?, status: SessionStatus, error: String?, pickUploads: () -> List<File>, pickTarget: (String) -> File?) {
    if (f == null || status != SessionStatus.CONNECTED) {
        if (status == SessionStatus.DISCONNECTED && error != null) Problem(error, dark = true)
        Foot(if (status == SessionStatus.DISCONNECTED) "Not connected. The files on the server show up here when this tab is connected." else "Connecting…")
        if (f != null) { Spacer(Modifier.weight(1f)); Transfers(f) }
        return
    }
    // The system's file window waits in an event of its own, not inside a click. One at a time.
    val scope = rememberCoroutineScope { Dispatchers.Main }; var picking by remember { mutableStateOf(false) }
    fun pick(how: () -> Unit) { scope.launch { if (!picking) { picking = true; try { how() } finally { picking = false } } } }
    var creating by remember { mutableStateOf(false) }; var renaming by remember { mutableStateOf<RemoteFile?>(null) }; var deleting by remember { mutableStateOf<RemoteFile?>(null) }
    fun download(x: RemoteFile) = pick { pickTarget(SftpFiles.localName(shown(x.name)))?.let { f.download(x, it) } }

    val ready = f.path.isNotEmpty() && !f.loading
    PathLine(shown(f.path))
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(4.dp)) {
        IconBtn(Icon.UP, "Up one folder", dark = true, enabled = ready && f.path != "/") { f.up() }
        IconBtn(Icon.REFRESH, "Refresh", dark = true, enabled = !f.loading) { f.refresh() }
        Spacer(Modifier.weight(1f))
        IconBtn(Icon.NEW_FOLDER, "New folder", dark = true, enabled = ready) { creating = true }
        IconBtn(Icon.UPLOAD, "Upload files", dark = true, enabled = ready && !f.checking) { pick { f.upload(pickUploads()) } }
    }
    Box(Modifier.weight(1f).fillMaxWidth().clip(R9).background(Ui.Dark.item).border(1.dp, Ui.Dark.line, R9)) {
        val list = remember(f.path) { LazyListState() }; var clicked by remember { mutableStateOf(0L) }
        // Many people double-click folders. The second click must not open whatever is under the mouse in the new list.
        fun enter(x: RemoteFile) { val now = System.nanoTime(); if (now - clicked > 400_000_000 || clicked == 0L) { clicked = now; f.open(x.path) } }
        LazyColumn(Modifier.fillMaxSize().padding(vertical = 4.dp), list) {
            items(f.items, { it.path }) { x ->
                FileRow(x, ready, if (x.isDirectory) ({ enter(x) }) else ({ download(x) }), listOf(
                    if (x.isDirectory) MenuItem("Open") { f.open(x.path) } else MenuItem("Download") { download(x) }, MenuItem("Rename") { renaming = x }, MenuItem("Delete", danger = true) { deleting = x }))
            }
        }
        if (f.items.isEmpty()) Box(Modifier.padding(12.dp)) { Foot(if (f.loading) "Loading…" else if (f.path.isEmpty()) "No files to show." else "This folder is empty.") }
        if (list.canScrollForward || list.canScrollBackward) VerticalScrollbar(rememberScrollbarAdapter(list), Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(vertical = 4.dp),
            style = defaultScrollbarStyle().copy(thickness = 6.dp, unhoverColor = Ui.Dark.muted.copy(alpha = .35f), hoverColor = Ui.Dark.muted.copy(alpha = .7f)))
    }
    f.problem?.let { Txt(it, size = 12.sp, color = Ui.Dark.danger, lines = 5, lineHeight = 18.sp) }
    if (f.transfers.isEmpty() && f.results.isEmpty() && f.problem == null) Foot("Click a folder to open it. Double-click a file to download it.") else Transfers(f)

    if (creating) NameDialog("New folder", "", "Create", { creating = false }, f::newFolder)
    renaming?.let { x -> NameDialog("Rename ${short(x.name)}", shown(x.name), "Rename", { renaming = null }) { name, done -> f.rename(x, name, done) } }
    deleting?.let { x ->
        Confirm("Delete ${short(x.name)}?",
            if (x.isLink) "Only the link is deleted, not what it points to." else if (x.isDirectory) "Only an empty folder can be deleted. This can't be undone." else "It is deleted from the server. This can't be undone.",
            "Delete", true, onClose = { deleting = null }) { f.delete(x) }
    }
    f.question?.let { q ->
        val n = q.old.size; val names = q.old.take(5).joinToString(", ") { short(it.name) } + if (n > 5) " and ${n - 5} more" else ""
        // Enter does nothing here: a second press of it from the file window must not replace anything.
        Modal(if (n == 1) "Replace ${short(q.old[0].name)}?" else "Replace $n files?", { f.answer(false) }, buttons = {
            Btn("Don't replace") { f.answer(false) }; Btn(if (n == 1) "Replace" else "Replace $n files", kind = Kind.DANGER) { f.answer(true) }
        }) {
            Hint(if (n == 1) "The server already has a file with this name in ${short(q.dir)}."
                else "The server already has $n files with these names in ${short(q.dir)}: $names.")
            Hint("The upload writes over the old file${if (n == 1) "" else "s"}. If it is stopped or fails, the old file is cut short and can't be brought back.")
            if (q.new.isNotEmpty()) Hint(if (q.new.size == 1) "${short(q.new[0].name)} is new and is uploaded either way." else "The other ${q.new.size} files are new and are uploaded either way.")
        }
    }
}

private val R9 = RoundedCornerShape(9.dp)

/** One line. The end of a long path says where you are, so the start gives way (Compose has no start ellipsis on the desktop). */
@Composable private fun PathLine(path: String) = BoxWithConstraints(Modifier.fillMaxWidth()) {
    val measure = rememberTextMeasurer(); val look = style(12.sp, Ui.Dark.soft, mono = true); val room = constraints.maxWidth
    val text = remember(path, room) {
        fun cut(n: Int) = if (n == 0) path else "…" + path.drop(n).dropWhile { it.isLowSurrogate() }
        fun fits(n: Int) = measure.measure(cut(n), look, softWrap = false, maxLines = 1).size.width <= room
        var from = 0; var to = path.length
        while (from < to) { val mid = (from + to) / 2; if (fits(mid)) to = mid else from = mid + 1 }
        cut(from)
    }
    Txt(text, Modifier.semantics { contentDescription = path }, 12.sp, Ui.Dark.soft, mono = true, lines = 1)
}

/** [act]: opens a folder with one click, or downloads a file with two. */
@Composable private fun FileRow(x: RemoteFile, enabled: Boolean, act: () -> Unit, menu: List<MenuItem>) {
    val s = source(); val hover by s.collectIsHoveredAsState(); val focused by s.collectIsFocusedAsState(); var at by remember { mutableStateOf<IntOffset?>(null) }; var more by remember { mutableStateOf(false) }
    val click = if (x.isDirectory) Modifier.clickable(s, null, enabled, role = Role.Button, onClick = act)
        else Modifier.onPreviewKeyEvent { e -> (enabled && focused && (e.key == Key.Enter || e.key == Key.NumPadEnter)).also { if (it && e.type == KeyEventType.KeyDown) act() } }
            .combinedClickable(s, null, enabled, onDoubleClick = act) {}
    Box(if (enabled) Modifier.onRightClick { at = it } else Modifier) {
        Row(Modifier.fillMaxWidth().height(32.dp).background(if ((hover || more || at != null) && enabled) Ui.Dark.hover else Color.Transparent).ring(s, RoundedCornerShape(5.dp), Ui.Dark.link).then(click)
            .padding(start = 10.dp, end = 6.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            Glyph(if (x.isDirectory) Icon.FOLDER else Icon.FILE, 15.dp, if (x.isDirectory) Ui.Dark.link else Ui.Dark.muted)
            Txt(shown(x.name), Modifier.weight(1f), 13.sp, Ui.Dark.ink, lines = 1)
            if (!x.isDirectory) Txt(humanSize(x.size), size = 11.sp, color = Ui.Dark.muted, lines = 1)
            Box {
                IconBtn(Icon.MORE, "More for ${shown(x.name)}", dark = true, enabled = enabled, size = 24.dp, glyph = 18.dp) { more = true }
                if (more) Menu(menu, minWidth = 150.dp) { more = false }
            }
        }
        at?.let { Menu(menu, it, 150.dp) { at = null } }
    }
}

@Composable private fun NameDialog(title: String, first: String, action: String, onClose: () -> Unit, submit: (String, (String?) -> Unit) -> Unit) {
    var name by remember { mutableStateOf(first) }; var problem by remember { mutableStateOf<String?>(null) }; var busy by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }; val scope = rememberCoroutineScope()   // ends with the dialog, so a late answer can't close the next one
    val ok = { if (name.isBlank()) problem = "Enter a name." else if (!busy) { busy = true; submit(name.trim()) { e -> scope.launch { busy = false; problem = e; if (e == null) onClose() } } } }
    Modal(title, onClose, 420.dp, ok, focus, buttons = { Btn("Cancel", onClick = onClose); Btn(action, kind = Kind.PRIMARY, enabled = !busy, onClick = ok) }) {
        Field(name, { name = it; problem = null }, "Name", problem = problem, focus = focus, onEnter = ok)
    }
}

/** What is being transferred now, and how the last ones ended. */
@Composable private fun Transfers(f: Files) {
    var asking by remember { mutableStateOf<Transfer?>(null) }
    f.transfers.firstOrNull()?.let { t ->
        val stopping by t.stop.collectAsState()
        Column(Modifier.fillMaxWidth().clip(R9).background(Ui.Dark.item).border(1.dp, Ui.Dark.line, R9).padding(horizontal = 12.dp, vertical = 10.dp), Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                Glyph(if (t.upload) Icon.UPLOAD else Icon.DOWN, 13.dp, Ui.Dark.muted)
                Txt(shown(t.name), Modifier.weight(1f), 13.sp, Ui.Dark.ink, FontWeight.SemiBold, lines = 1)
                TextBtn("Cancel", color = Ui.Dark.link, size = 12.sp, enabled = !stopping) { if (t.replaces) asking = t else f.cancel(t) }
            }
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                Box(Modifier.weight(1f).height(4.dp).clip(CircleShape).background(Ui.Dark.chosen)
                    .semantics { contentDescription = if (t.upload) "Uploading" else "Downloading"; progressBarRangeInfo = ProgressBarRangeInfo(t.percent / 100f, 0f..1f) }) {
                    Box(Modifier.fillMaxWidth(t.percent / 100f).fillMaxHeight().background(Ui.Dark.link))
                }
                Txt(if (stopping) "Stopping…" else "${t.percent}%", size = 12.sp, color = Ui.Dark.muted)
            }
            if (f.transfers.size > 1) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Txt("${f.transfers.size - 1} more waiting", Modifier.weight(1f), 12.sp, Ui.Dark.muted); TextBtn("Remove", color = Ui.Dark.link, size = 12.sp) { f.dropWaiting() }
            }
        }
    }
    if (f.results.isNotEmpty()) Column(Modifier.fillMaxWidth().heightIn(max = 170.dp).verticalScroll(rememberScrollState()), Arrangement.spacedBy(6.dp)) {
        f.results.forEach { r -> Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp)) {
            Txt(r.text, Modifier.weight(1f), 12.sp, if (r.bad) Ui.Dark.danger else Ui.Dark.soft, lineHeight = 18.sp)
            IconBtn(Icon.CLOSE, "Dismiss", dark = true, color = Ui.Dark.muted, size = 20.dp, glyph = 10.dp) { f.results -= r }
        } }
    }
    asking?.takeIf { it in f.transfers }?.let { t ->
        Confirm("Stop replacing ${short(t.name)}?", "The old file on the server is already partly overwritten. If you stop now, it stays cut short until you upload it again. The upload goes on until you answer.",
            "Stop upload", true, "Keep uploading", { asking = null }) { f.cancel(t) }
    }
}
