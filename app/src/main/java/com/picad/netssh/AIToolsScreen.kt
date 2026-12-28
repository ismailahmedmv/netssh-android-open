package com.picad.netssh

import android.os.Handler
import android.os.Looper
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.schmizz.sshj.SSHClient
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Checks one server and installs tools on it. An install goes on when its page is closed, and the page shows it again when it is opened. Use it on the main thread. */
class AIInstaller private constructor(val host: Host) {
    enum class Phase { CHECKING, READY, INSTALLING, DONE, FAILED }
    /** [version]: it works now. [problem]: it doesn't. Neither: it is waiting or [running]. */
    data class Row(val running: Boolean = false, val version: String? = null, val problem: String? = null)

    companion object {
        private val installing = mutableMapOf<String, AIInstaller>()
        fun of(h: Host) = installing[h.id] ?: AIInstaller(h).also { it.check() }
    }

    val phase = mutableStateOf(Phase.CHECKING); val problem = mutableStateOf("")
    val server = mutableStateOf<AIServer?>(null)
    val chosen = mutableStateOf(emptySet<String>())
    val rows = mutableStateMapOf<String, Row>(); val log = mutableStateListOf<String>(); val notes = mutableStateListOf<String>()
    private val main = Handler(Looper.getMainLooper())
    private val passwords = passwordAsker()
    private var link: SshLink? = null; private var worker: Thread? = null

    /** Runs [work] with a connection: an open terminal's, or its own. [done] gets the failure, if any. */
    private fun run(work: (SSHClient) -> Unit, done: (Exception?) -> Unit) {
        val shared = Sessions.open.firstOrNull { it.host.id == host.id && it.connected.value }?.client
        val own = if (shared == null) SshLink(Vault.host(host.id) ?: host) else null
        link = own
        worker = thread(name = "ai-tools", isDaemon = true) {
            val e = try { work(shared ?: own!!.connect(passwords)); null } catch (e: Exception) { e } finally { own?.close() }
            main.post { done(e) }
        }
    }
    private fun failed(e: Exception) { phase.value = Phase.FAILED; problem.value = friendlySshError(e) }

    fun check() {
        phase.value = Phase.CHECKING
        var found: AIServer? = null
        run({ c ->
            c.startSession().use { s ->
                val limit = later(120_000) { s.close() }
                try { found = AIServer(s.exec(AIShell.wrap(AIShell.check)).inputStream.bufferedReader().readText()) } finally { limit.cancel(false) }
            }
        }) { e ->
            val i = found
            if (e != null) return@run failed(e)
            if (i == null || !i.supported) { phase.value = Phase.FAILED; problem.value = "This server runs ${i?.os?.ifEmpty { null } ?: "an unknown system"}. AI tools can be installed on Linux and macOS servers."; return@run }
            server.value = i; phase.value = Phase.READY
        }
    }

    fun toggle(t: AITool) { if (phase.value == Phase.READY && server.value?.canInstall(t) == true) chosen.value = if (t.id in chosen.value) chosen.value - t.id else chosen.value + t.id }

    fun install() {
        val info = server.value ?: return; val tools = AITool.all.filter { it.id in chosen.value }
        if (phase.value != Phase.READY || tools.isEmpty()) return
        phase.value = Phase.INSTALLING; installing[host.id] = this
        tools.forEach { rows[it.id] = Row() }
        run({ c -> for (t in tools) installOne(t, c, info.curl) }) { e ->
            installing -= host.id; chosen.value = emptySet()
            if (e == null) phase.value = Phase.DONE else { failed(e); tools.forEach { if (rows[it.id]?.version == null) rows -= it.id } }
        }
    }
    private fun installOne(t: AITool, c: SSHClient, curl: Boolean) {
        fun say(line: String) { main.post { log += line; if (log.size > 500) log.removeRange(0, log.size - 500) } }
        main.post { rows[t.id] = Row(running = true) }
        say("$ " + t.command(curl))
        val out = AIOutput(::say)
        c.startSession().use { s ->
            val cmd = s.exec(AIShell.wrap(AIShell.install(t, curl)))
            val text = cmd.inputStream.reader(); val buf = CharArray(4096)
            while (true) { val n = text.read(buf); if (n < 0) break; out.feed(String(buf, 0, n)) }
            out.end(); runCatching { cmd.join(5, TimeUnit.SECONDS) }
        }
        val v = out.version
        if (v.isNotEmpty()) { say("$ ${t.id} --version"); say(v) }
        main.post {
            rows[t.id] = if (v.isEmpty()) Row(problem = "The install did not finish. See the output below.") else Row(version = v)
            if (v.isNotEmpty()) notes += "To start ${t.name}, connect to ${host.title} and type ${t.id}."
            out.pathAdded?.let { (folder, file) -> notes += "$folder was not on your PATH. NET SSH added it to $file, so ${t.id} works in new sessions." }
        }
    }

    /** The page was closed. An install goes on; a check is dropped, together with its question. */
    fun release() {
        if (phase.value == Phase.INSTALLING) return
        worker?.interrupt(); link?.let { thread { it.close() } }
    }
}

private val Good: Color get() = if (Look.p.value.dark) Color(0xFF6FDC9F) else Color(0xFF1B7F4B)
private val Careful: Color get() = if (Look.p.value.dark) Color(0xFFFFB454) else Color(0xFF9A5B00)

@Composable fun AIToolsScreen(host: Host, onDone: () -> Unit) {
    val m = remember(host.id) { AIInstaller.of(host) }
    DisposableEffect(m) { onDispose { m.release() } }
    BackHandler { onDone() }
    val phase = m.phase.value; val info = m.server.value
    Scaffold(containerColor = Navy, topBar = { TopTitle("AI Tools on ${host.title}", onDone) }, bottomBar = {
        val n = m.chosen.value.size
        val (label, go) = when (phase) {
            AIInstaller.Phase.READY -> (when (n) { 0 -> "Choose tools to install"; 1 -> "Install 1 tool"; else -> "Install $n tools" }) to if (n > 0) m::install else null
            AIInstaller.Phase.INSTALLING -> "Installing…" to null
            AIInstaller.Phase.DONE -> "Done" to onDone
            else -> return@Scaffold
        }
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp)) {
            if (phase == AIInstaller.Phase.INSTALLING) Text("You can leave this page. Keep NET SSH open until it is done.", color = Muted, fontSize = 13.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp))
            Button({ go?.invoke() }, Modifier.fillMaxWidth().heightIn(min = 52.dp), enabled = go != null, shape = RoundedCornerShape(14.dp), colors = ButtonDefaults.buttonColors(containerColor = Accent, contentColor = OnAccent, disabledContainerColor = Chip, disabledContentColor = Muted)) {
                Text(label, fontSize = 16.sp, fontWeight = FontWeight.SemiBold) }
        }
    }) { pad ->
        LazyColumn(Modifier.padding(pad).fillMaxSize()) {
            item {
                Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) { when (phase) {
                    AIInstaller.Phase.CHECKING -> Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp); Spacer(Modifier.width(10.dp)); Text("Checking the server…", color = Muted) }
                    AIInstaller.Phase.FAILED -> { Text(m.problem.value, color = Danger); TextButton({ m.check() }, contentPadding = PaddingValues(0.dp)) { Text("Try again") } }
                    else -> if (info != null) Row(verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Default.Check, null, tint = Good, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(info.summary, color = Ink, fontSize = 14.sp) }
                } }
            }
            if (info != null && phase != AIInstaller.Phase.FAILED && phase != AIInstaller.Phase.CHECKING) {
                items(AITool.all.filter { !it.more }, key = { it.id }) { ToolRow(it, info, m) }
                item { Section("More") }
                items(AITool.all.filter { it.more }, key = { it.id }) { ToolRow(it, info, m) }
                item { Text("Installs to your home folder on the server, without sudo.", color = Muted, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) }
            }
            items(m.notes) { Text(it, color = Ink, fontSize = 14.sp, modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp)) }
            if (m.log.isNotEmpty()) item { Output(m.log) }
            item { Spacer(Modifier.height(16.dp)) }
        }
    }
}

@Composable private fun ToolRow(t: AITool, info: AIServer, m: AIInstaller) {
    val r = m.rows[t.id]; val blocker = info.blocker(t); val have = r?.version ?: info.installed[t.id]
    val on = t.id in m.chosen.value; val can = m.phase.value == AIInstaller.Phase.READY && info.canInstall(t)
    val state = when {
        r?.problem != null -> r.problem to Danger
        r != null && r.version == null -> (if (r.running) "Installing…" else "Waiting…") to Muted
        have != null && r?.version == null && info.canInstall(t) -> "Installed · $have. ${if (on) "Will be updated" else "Tap to update"} to ${t.version}." to Good
        have != null -> "Installed · $have" to Good
        blocker != null -> blocker to Careful
        else -> t.needs to Muted
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).clip(RoundedCornerShape(Radius)).card().toggleable(on, can, Role.Checkbox) { m.toggle(t) }
        .heightIn(min = 62.dp).padding(horizontal = 12.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
        val mark = Modifier.size(26.dp).clip(CircleShape)
        when {
            r?.running == true && r.version == null && r.problem == null -> CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
            r?.problem != null -> Icon(Icons.Default.Error, null, tint = Danger, modifier = Modifier.size(26.dp))
            on && r?.version == null -> Box(mark.background(Accent), contentAlignment = Alignment.Center) { Icon(Icons.Default.Check, null, tint = OnAccent, modifier = Modifier.size(16.dp)) }
            have != null -> Box(mark.background(Color(0xFF2F9E6F)), contentAlignment = Alignment.Center) { Icon(Icons.Default.Check, null, tint = Color.White, modifier = Modifier.size(16.dp)) }
            else -> Box(mark.border(2.dp, if (can) Muted else Chip, CircleShape))
        }
        Spacer(Modifier.width(13.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(t.name, color = Ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f)); Spacer(Modifier.width(8.dp)); Text(t.maker, color = Muted, fontSize = 13.sp) }
            Text(state.first, color = state.second, fontSize = 13.sp)
            if (have == null) info.warning(t)?.let { Text(it, color = Careful, fontSize = 13.sp) }
        }
    }
}

@Composable private fun Output(lines: List<String>) {
    val scroll = rememberScrollState()
    LaunchedEffect(lines.size, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Output", color = Ink, fontSize = 17.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f)); TextButton({ Clip.copy(lines.joinToString("\n")) }) { Text("Copy") } }
    Text(lines.joinToString("\n"), color = Color(0xFFD9D9D9), fontSize = 11.sp, lineHeight = 15.sp, fontFamily = FontFamily.Monospace,
        modifier = Modifier.padding(horizontal = 16.dp).fillMaxWidth().height(200.dp).clip(RoundedCornerShape(10.dp)).background(Color(0xFF14171F)).verticalScroll(scroll).padding(10.dp))
}
