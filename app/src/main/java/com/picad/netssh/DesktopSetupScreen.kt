package com.picad.netssh

import android.os.Handler
import android.os.Looper
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.schmizz.sshj.SSHClient
import kotlin.concurrent.thread

// "Set up Desktop": looks at what a server has for a desktop, and with the user's OK installs and starts x11vnc there, with Undo.
// What runs on the server is in DesktopSetup.kt. Nothing runs before the user has tapped the button that says so.

/** The hosts that were set up from this phone, so Edit Host can offer Undo. Only a hint: the server itself knows best. */
object DesktopSetupMemory {
    private val prefs get() = Clip.ctx.getSharedPreferences("desktop", android.content.Context.MODE_PRIVATE)
    fun has(h: Host) = prefs.getBoolean("set-up-${h.id}", false)
    fun set(h: Host, on: Boolean) = prefs.edit().run { if (on) putBoolean("set-up-${h.id}", true) else remove("set-up-${h.id}") }.apply()
}

/** Use it on the main thread. */
class DesktopSetupModel(val host: Host, val undoing: Boolean) {
    enum class Phase { LOOKING, FOUND, COMMANDS, PASSWORD, WRONG, WORKING, DONE, ASK_UNDO, UNDONE, DENIED, FAILED }
    var phase by mutableStateOf(Phase.LOOKING); private set
    /** What it is doing, or what went wrong. */
    var text by mutableStateOf(""); private set
    var check by mutableStateOf<DesktopCheck?>(null); private set
    /** The packages that the setup added. */
    var added by mutableStateOf(emptyList<String>()); private set
    /** x11vnc is still there after Undo, because another program needs it. */
    var stays by mutableStateOf(false); private set
    var isUndo by mutableStateOf(undoing); private set

    private val main = Handler(Looper.getMainLooper())
    private val passwords = passwordAsker()
    private var link: SshLink? = null; private var client: SSHClient? = null; private var worker: Thread? = null; private var ended = false
    /** Counts the steps. An answer to an earlier one is dropped. */
    private var step = 0

    val user get() = host.username.ifBlank { Vault.identity(host.identityId)?.username ?: "" }
    val install get() = check?.result as? DesktopCheck.Result.Install
    val screen get() = check?.screen
    /** Whether NET SSH may install isn't known before it has tried. */
    val unsure get() = install?.admin == false && check?.hasSudo == true
    val possible get() = check?.result is DesktopCheck.Result.Ready || install?.let { it.command != null && (it.admin || unsure) } == true
    /** The command that the server's password is for. */
    var adminCommand by mutableStateOf(""); private set

    fun show(p: Phase) { phase = p }
    fun end() { ended = true; step++; worker?.interrupt(); passwords.forget(); link?.let { l -> thread { l.close() } } }

    private fun work(say: String, looking: Boolean = false, f: (SSHClient) -> Phase) {
        phase = if (looking) Phase.LOOKING else Phase.WORKING; text = say; val mine = ++step
        worker = thread(name = "desktop-setup", isDaemon = true) {
            var why = ""
            val next = try { f(connected()) } catch (e: Exception) { why = friendlySshError(e); if (e is SignInCancelled) null else Phase.FAILED }
            main.post { if (mine == step && !ended) { text = why; if (next == null) cancelled = true else phase = next } }
        }
    }
    /** The user took back the sign-in, so the page can go. */
    var cancelled by mutableStateOf(false); private set
    /** One connection of its own for all steps. */
    private fun connected(): SSHClient {
        client?.takeIf { it.isConnected && it.isAuthenticated }?.let { return it }
        link?.close()
        return SshLink(Vault.host(host.id) ?: host).also { link = it }.connect(passwords).also { client = it }
    }
    private fun later(f: () -> Unit) { main.post { if (!ended) f() } }

    fun look() = work("", looking = true) { c ->
        val i = DesktopSetup.check(c)
        if (i.os.isEmpty()) throw SshError("The server's answer wasn't clear. It may not allow commands.")
        later { check = i; added = i.packages; DesktopSetupMemory.set(host, i.isSetUp) }
        if (!undoing) Phase.FOUND else if (i.isSetUp) Phase.ASK_UNDO else Phase.UNDONE
    }
    /** Installs when it has to, makes the password and starts sharing. [password]: of the account on the server, for sudo. */
    fun setUp(password: String? = null) {
        isUndo = false; val command = install?.command; val screen = screen
        work(if (command == null) "Starting…" else "Installing x11vnc on ${host.title}…") { c ->
            if (command != null) later { adminCommand = command; DesktopSetupMemory.set(host, true) }   // it goes on when the connection breaks, and then Edit host has to offer Undo
            if (command != null) when (val a = DesktopSetup.answer(DesktopSetup.run(c, DesktopSetup.installScript(command, password != null), password, 600)).also { a ->
                if (a == DesktopSetup.Answer.Password || a == DesktopSetup.Answer.Wrong || a == DesktopSetup.Answer.Denied) later { DesktopSetupMemory.set(host, check?.isSetUp == true) }
            }) {
                is DesktopSetup.Answer.Ok -> later { added = a.packages; text = "Starting…" }
                DesktopSetup.Answer.Password -> return@work Phase.PASSWORD
                DesktopSetup.Answer.Wrong -> return@work Phase.WRONG
                DesktopSetup.Answer.Denied -> return@work Phase.DENIED
                is DesktopSetup.Answer.Failed -> throw SshError("x11vnc could not be installed." + if (a.why.isEmpty()) "" else " The server said:\n${a.why}")
            }
            val r = screen?.let { DesktopSetup.running(DesktopSetup.run(c, DesktopSetup.startScript(it, host.desktopPortNumber, true))) } ?: throw SshError("The password for the desktop could not be made on the server.")
            later { DesktopSetupMemory.set(host, true) }
            if (r.port == 0) throw SshError("x11vnc is installed, but it didn't start. Its messages are in ~/.netssh/desktop.log on the server.")
            // Looks again, so what the next screen says is what is there.
            if ((DesktopSetup.check(c).result as? DesktopCheck.Result.Shared)?.open == true) throw SshError("The desktop can be reached without SSH. Undo the setup, or close ports 5900 to 5903 in the server's firewall.")
            Phase.DONE
        }
    }
    fun undo(password: String? = null) {
        isUndo = true; val packages = added; val root = check?.isRoot == true
        work("Undoing the setup on ${host.title}…") { c ->
            val text = DesktopSetup.run(c, DesktopSetup.undoScript(packages, root, password != null), password, 600)
            later { adminCommand = DesktopSetup.command(text).orEmpty() }
            when (val a = DesktopSetup.answer(text)) {
                is DesktopSetup.Answer.Ok -> { later { stays = a.packages.isNotEmpty(); DesktopSetupMemory.set(host, false) }; Phase.UNDONE }
                DesktopSetup.Answer.Password -> Phase.PASSWORD
                DesktopSetup.Answer.Wrong -> Phase.WRONG
                DesktopSetup.Answer.Denied -> Phase.DENIED
                is DesktopSetup.Answer.Failed -> throw SshError("x11vnc could not be removed." + if (a.why.isEmpty()) "" else " The server said:\n${a.why}")
            }
        }
    }
    fun again() { isUndo = undoing; look() }
}

private val Good: Color get() = if (Look.p.value.dark) Color(0xFF6FDC9F) else Color(0xFF1B7F4B)
private val Careful: Color get() = if (Look.p.value.dark) Color(0xFFFFB454) else Color(0xFF9A5B00)

/** [open]: opens the desktop, on this port when it isn't the usual one. Null where only Undo is offered. */
@Composable fun DesktopSetupScreen(host: Host, undo: Boolean = false, terminal: (() -> Unit)? = null, open: ((Int?) -> Unit)? = null, onDone: () -> Unit) {
    val m = remember(host.id) { DesktopSetupModel(host, undo).also { it.look() } }
    DisposableEffect(m) { onDispose { m.end() } }
    LaunchedEffect(m.cancelled) { if (m.cancelled) onDone() }
    fun back() { when (m.phase) { DesktopSetupModel.Phase.COMMANDS -> m.show(DesktopSetupModel.Phase.FOUND); else -> onDone() } }
    BackHandler { back() }
    var password by remember(m.phase) { mutableStateOf("") }; var copied by remember(m.phase) { mutableStateOf(false) }
    fun send() { if (password.isNotEmpty()) password.let { if (m.isUndo) m.undo(it) else m.setUp(it) } }
    val name = host.title; val ownerCommand = if (m.isUndo) m.adminCommand.ifEmpty { null } else m.install?.command
    val steps = m.screen?.let { s -> DesktopSetup.shown(s, host.desktopPortNumber).let { (pw, start) -> listOfNotNull(m.install?.command?.let { "Install the program that shares the screen" to it }, "Make a random password for the desktop" to pw, "Share the screen that is already running" to start) } }.orEmpty()

    Scaffold(containerColor = Navy, topBar = { TopTitle(if (undo) "Undo Desktop Setup" else "Set up Desktop", ::back) }, bottomBar = {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().imePadding().padding(horizontal = 16.dp, vertical = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            @Composable fun main(t: String, enabled: Boolean = true, tap: () -> Unit) = Button(tap, Modifier.widthIn(max = 560.dp).fillMaxWidth().heightIn(min = 52.dp), enabled = enabled, shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Accent, contentColor = OnAccent, disabledContainerColor = Chip, disabledContentColor = Muted)) { Text(t, fontSize = 16.sp, fontWeight = FontWeight.SemiBold) }
            @Composable fun second(t: String, tap: () -> Unit) = TextButton(tap, Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(t, color = Accent, fontSize = 15.sp) }
            @Composable fun copy(t: String, what: String) = second(if (copied) "Copied" else t) { Clip.copy(what); copied = true }
            when (m.phase) {
                DesktopSetupModel.Phase.LOOKING, DesktopSetupModel.Phase.WORKING -> {}
                DesktopSetupModel.Phase.FOUND -> {
                    val r = m.check?.result
                    if (m.possible) { main("Set up and connect") { m.setUp() }; second("Show the commands first") { m.show(DesktopSetupModel.Phase.COMMANDS) } }
                    else if (r is DesktopCheck.Result.Shared) main("Open Desktop") { onDone(); open?.invoke(r.port) }
                    else { main("Check Again") { m.again() }; ownerCommand?.let { copy("Copy the command", it) } }
                }
                DesktopSetupModel.Phase.COMMANDS -> { main("Set up and connect") { m.setUp() }; copy("Copy the commands", steps.joinToString("\n") { it.second }) }
                DesktopSetupModel.Phase.PASSWORD, DesktopSetupModel.Phase.WRONG -> {
                    main(if (m.isUndo) "Remove" else "Install", password.isNotEmpty(), ::send)
                    if (terminal != null && !m.isUndo) second("Copy Command and Open Terminal") { Clip.copy(m.adminCommand); onDone(); terminal() }
                }
                DesktopSetupModel.Phase.DONE -> main("Open Desktop") { onDone(); open?.invoke(null) }
                DesktopSetupModel.Phase.ASK_UNDO -> main("Undo the Setup") { m.undo() }
                DesktopSetupModel.Phase.UNDONE -> main("Done", tap = onDone)
                DesktopSetupModel.Phase.DENIED -> { main("Check Again") { m.again() }; ownerCommand?.let { copy("Copy the command", it) } }
                DesktopSetupModel.Phase.FAILED -> main("Check Again") { m.again() }
            }
        }
    }) { pad ->
        Box(Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 560.dp).fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                @Composable fun cannot(what: String, why: String) {
                    Head("This needs the server's owner"); Say(if (m.isUndo) "Nothing has been removed." else "NET SSH only looked. Nothing has been installed or changed.")
                    Box2 { if (!m.isUndo) { Running(m); Item(false, "No VNC server found", "Needed to share that screen") }; Item(null, what, why) }
                    Small("What you can do")
                    Box2 { Say("Ask the person who runs this server to ${if (m.isUndo) "remove" else "install"} x11vnc${if (ownerCommand == null) "" else " with this command"}. Then tap Check Again.", Ink); ownerCommand?.let { Code(it) } }
                    if (!m.isUndo) Say("NET SSH can do the rest without administrator rights.")
                }
                val undoText = if (m.added.isEmpty()) "Undo removes the desktop's password. x11vnc stays, because NET SSH didn't install it."
                    else "Undo removes the ${if (m.added.size == 1) "package" else "${m.added.size} packages"} and the password. Your other programs stay as they are."
                when (m.phase) {
                    DesktopSetupModel.Phase.LOOKING -> { Head("Checking $name"); Say("NET SSH only looks. Nothing is installed or changed."); Wait() }
                    DesktopSetupModel.Phase.FOUND -> when (val r = m.check?.result) {
                        is DesktopCheck.Result.Install, is DesktopCheck.Result.Ready -> if (r is DesktopCheck.Result.Install && r.command == null) cannot("NET SSH can't install on this system", "It doesn't know the package manager of ${m.check?.system?.ifEmpty { null } ?: "this system"}.")
                            else if (r is DesktopCheck.Result.Install && !r.admin && !m.unsure) cannot("“${m.user}” may not install programs", "This account has no administrator rights on $name.")
                            else {
                                Head("Checked $name"); Say("NET SSH only looked. Nothing has been installed or changed.")
                                Box2 { Running(m); if (m.install != null) Item(false, "No VNC server found", "Needed to share that screen") else Item(true, "x11vnc is installed", "It can share that screen"); Item(true, "No desktop port is open", "Good. It must stay that way."); if (m.unsure) Item(false, "“${m.user}” may need more rights", "If this account may not install programs, $name will say so, and nothing changes.") }
                                Small("If you agree, NET SSH will")
                                Box2 {
                                    listOfNotNull("Install x11vnc (may ask for your server password once)".takeIf { m.install != null }, "Share the screen already running, with its own password", "Listen on localhost, reachable only by SSH").forEachIndexed { n, t -> Say("${n + 1}. $t", Ink) }
                                    Text("Open programs keep running. Undo removes it.", color = Muted, fontSize = 13.sp)
                                }
                            }
                        is DesktopCheck.Result.Shared -> {
                            Head("A desktop is already shared"); Say("$name has a VNC server on port ${r.port}. Nothing has to be installed.")
                            if (r.open) Box2 { Item(false, "It doesn't only listen on the server itself", "Set that VNC server to localhost only, or close port ${r.port} in the firewall.") }
                        }
                        DesktopCheck.Result.MacOff -> { Head("Screen Sharing is off"); Say("Turn it on, on $name: System Settings › General › Sharing › Screen Sharing. Then tap Check Again.") }
                        DesktopCheck.Result.Wayland -> { Head("This desktop can't be shared yet"); Say("It uses Wayland, which x11vnc can't share. When you sign in on $name itself, choose the “Xorg” or “X11” kind of desktop, if there is one. Then tap Check Again.") }
                        DesktopCheck.Result.NoDesktop -> { Head("No desktop is running"); Say("Nobody is signed in to a desktop on $name, or it has none. Start one there first. Then tap Check Again.") }
                        else -> { Head("Not possible here"); Say("NET SSH can set up the desktop on Linux servers and use the Screen Sharing of a Mac. $name runs ${m.check?.os?.ifEmpty { null } ?: "an unknown system"}.") }
                    }
                    DesktopSetupModel.Phase.COMMANDS -> {
                        Head("What NET SSH will run"); Say("These are the commands. Nothing runs until you tap the button.")
                        Box2 { steps.forEachIndexed { n, (t, c) -> Say("${n + 1}. $t", Ink); Code(c) } }
                        Box2 { Item(true, "Only reachable on the server itself", "“-localhost” means that nobody can reach it from the internet. NET SSH goes there through SSH."); Item(true, "Runs only while you use it", "It starts when you open Desktop and stops when you close it.") }
                    }
                    DesktopSetupModel.Phase.PASSWORD, DesktopSetupModel.Phase.WRONG -> {
                        val focus = remember { FocusRequester() }
                        Head(if (m.isUndo) "Password for removing" else "Password for installing")
                        if (m.phase == DesktopSetupModel.Phase.WRONG) Say("$name didn't accept that password. Try again.", Danger)
                        else Say("$name asks for the password of “${m.user}” before it ${if (m.isUndo) "removes" else "installs"} a program. Nothing has been ${if (m.isUndo) "removed" else "installed"} yet.")
                        OutlinedTextField(password, { password = it }, label = { Text("Password of “${m.user}” on $name") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth().focusRequester(focus),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Go), keyboardActions = KeyboardActions(onGo = { send() }))
                        LaunchedEffect(m.phase) { focus.requestFocus() }
                        Say("NET SSH sends it once, through SSH, for this one step. It is not saved.")
                        Box2 { Code(m.adminCommand) }
                        if (terminal != null && !m.isUndo) { Small("Or do it yourself"); Say("You can copy the command, run it in the terminal, and then come back here.") }
                    }
                    DesktopSetupModel.Phase.WORKING -> { Head(m.text); Say("This can take a minute." + (if (m.isUndo) "" else " Your open programs keep running.") + " It goes on by itself when you close this page."); Wait() }
                    DesktopSetupModel.Phase.DONE -> {
                        Head("$name is ready"); Say("You can open its desktop now." + if (host.desktopViewOnly == false) "" else " It opens as view only.")
                        Box2 {
                            if (m.added.isNotEmpty()) Item(true, "x11vnc is installed", "${if (m.added.size == 1) "1 package was" else "${m.added.size} packages were"} added. Nothing was removed.")
                            Item(true, "It shares the screen that is running", "Your open programs kept running.")
                            Item(true, "It is only reachable through SSH", "It listens only on the server itself, and only while you use it.")
                            Item(true, "It has its own password", "NET SSH made it. It is kept on $name, readable only for your account there.")
                        }
                        Small("Changed your mind?")
                        Box2 { Say("$undoText You can also do this later in Edit host.", Ink); TextButton({ m.undo() }, contentPadding = PaddingValues(0.dp)) { Text("Undo the setup", color = Danger, fontSize = 15.sp) } }
                    }
                    DesktopSetupModel.Phase.ASK_UNDO -> { Head("Undo the setup on $name?"); Say(undoText) }
                    DesktopSetupModel.Phase.UNDONE -> if (m.check?.isSetUp == true || !undo) { Head("The setup is gone"); Say(if (m.stays) "The password is removed, and the desktop is no longer shared. x11vnc stays, because another program on $name needs it." else "Everything that NET SSH set up for the desktop on $name is removed.") } else { Head("Nothing to undo"); Say("NET SSH's desktop setup isn't on $name.") }
                    DesktopSetupModel.Phase.DENIED -> cannot("“${m.user}” may not ${if (m.isUndo) "remove" else "install"} programs", "This account has no administrator rights on $name.")
                    DesktopSetupModel.Phase.FAILED -> { Head("That didn't work"); Say(m.text) }
                }
            }
        }
    }
}

@Composable private fun Head(t: String) = Text(t, color = Ink, fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite })
@Composable private fun Say(t: String, c: Color = Muted) = Text(t, color = c, fontSize = 15.sp, lineHeight = 21.sp)
@Composable private fun Small(t: String) = Text(t, color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 4.dp).semantics { heading() })
@Composable private fun Wait() = Box(Modifier.fillMaxWidth().padding(top = 24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp) }
@Composable private fun Box2(content: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Panel).padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
@Composable private fun Code(t: String) = SelectionContainer { Text(t, color = Ink, fontSize = 12.sp, lineHeight = 18.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Chip).padding(10.dp)) }
/** [good]: true fine, false missing, null not possible. */
@Composable private fun Item(good: Boolean?, t: String, why: String) = Row(Modifier.fillMaxWidth().semantics(true) {}) {
    Icon(when (good) { true -> Icons.Default.Check; false -> Icons.Default.ErrorOutline; null -> Icons.Default.Close }, when (good) { true -> "Good"; false -> "Missing"; null -> "Not possible" }, Modifier.padding(top = 2.dp).size(20.dp), when (good) { true -> Good; false -> Careful; null -> Danger })
    Spacer(Modifier.width(12.dp))
    Column { Text(t, color = Ink, fontSize = 16.sp); Text(why, color = Muted, fontSize = 13.sp, lineHeight = 18.sp) }
}
@Composable private fun Running(m: DesktopSetupModel) = Item(true, "Desktop already running", "${m.screen?.desktop?.ifEmpty { null } ?: "A screen"} on display ${m.screen?.display.orEmpty()}")
