package com.picad.netssh.desktop

import androidx.compose.runtime.remember
import androidx.compose.ui.window.application
import com.picad.netssh.*
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import java.awt.GraphicsEnvironment
import java.awt.KeyboardFocusManager
import java.awt.Robot
import java.awt.Window
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import javax.imageio.ImageIO
import javax.swing.SwingUtilities
import kotlin.concurrent.thread
import kotlin.test.*

/**
 * The real window against a real OpenSSH server on this computer, driven with the mouse and the keyboard. Needs a display with a window manager:
 * NETSSH_SSHD=/usr/sbin/sshd NETSSH_SHOTS=/tmp/shots xvfb-run -a -s "-screen 0 1400x900x24" sh -c 'openbox & ./gradlew :app:test --rerun --tests "*WindowTest"'
 */
class WindowTest {
    private val shots = System.getenv("NETSSH_SHOTS")?.let { File(it).apply { mkdirs() } }
    private lateinit var app: App
    private lateinit var root: File
    private val robot by lazy { Robot().apply { autoDelay = 15 } }
    private val window get() = Window.getWindows().first { it.isShowing && it is java.awt.Frame }

    private fun <T> edt(f: () -> T): T { var r: Result<T>? = null; SwingUtilities.invokeAndWait { r = runCatching(f) }; return r!!.getOrThrow() }
    private fun wait(what: String, ok: () -> Boolean) { val end = System.nanoTime() + 15_000_000_000; while (!edt(ok)) { if (System.nanoTime() > end) { shot("failed"); fail("Timed out: $what") }; Thread.sleep(30) } }
    private fun shot(name: String) { if (shots != null) { Thread.sleep(500); val all = robot.createMultiResolutionScreenCapture(edt { window.bounds }).resolutionVariants.last() as java.awt.image.BufferedImage; ImageIO.write(all, "png", File(shots, "$name.png")) } }
    private fun click(x: Int, y: Int, button: Int = InputEvent.BUTTON1_DOWN_MASK, times: Int = 1) {
        val at = edt { window.locationOnScreen }; robot.mouseMove(at.x + x, at.y + y); Thread.sleep(60)
        repeat(times) { robot.mousePress(button); robot.mouseRelease(button) }; Thread.sleep(120)
    }
    private fun press(vararg keys: Int) { keys.forEach(robot::keyPress); keys.reversed().forEach(robot::keyRelease); Thread.sleep(80) }

    @Test fun everything() {
        val sshd = System.getenv("NETSSH_SSHD"); assumeTrue("NETSSH_SSHD not set", sshd != null); assumeFalse("needs a display", GraphicsEnvironment.isHeadless())
        val dir = Files.createTempDirectory("netssh-window").toFile(); root = dir; File(dir, "server").mkdir(); File(dir, "server/notes.txt").writeText("old"); File(dir, "server/logs").mkdir()
        val server = LocalSshd(sshd!!, File(dir, "sshd"))
        try {
            val home = File(dir, "app"); Secrets.init(home, protectorFor(home)); Vault.init(home); SyncCenter.init(home); sample(server)
            start(); shot("1-hosts")
            // A double-click on the first host. The key question is answered with Enter.
            click(600, 300, times = 2)
            wait("host key question") { app.questions.size == 1 }; shot("2-host-key")
            // A tab that is closed takes its question with it. Enter does not answer it, a click does.
            edt { app.closeNow(app.tabs[0]) }; wait("question gone") { app.questions.isEmpty() && app.overlays.value == 0 }
            edt { app.connect(Vault.s.hosts[0]) }; wait("host key question again") { app.questions.size == 1 && app.overlays.value == 1 }
            press(KeyEvent.VK_ENTER); Thread.sleep(700); press(KeyEvent.VK_ENTER); assertEquals(1, edt { app.questions.size }, "Enter must not trust a server")
            click(823, 495); wait("connected") { app.tabs.size == 1 && up(0) }
            Thread.sleep(700); run("a"); shot("3-terminal")

            // A snippet that asks for a value. After it, and after a dialog that is closed, the keyboard is back in the terminal.
            edt { Vault.update { it.copy(snippets = listOf(Snippet(name = "Make a file", script = "touch $dir/{{FILE}}")) + it.snippets) } }
            Thread.sleep(300); click(side(0), 130); wait("snippet question") { app.overlays.value == 1 }
            type("b"); shot("4-snippet"); press(KeyEvent.VK_ENTER); wait("snippet ran") { File(dir, "b").exists() }
            run("c")

            // The files of the server, a new one, and the question before one is replaced.
            click(side(1), 76); wait("files") { tab(0).files?.path?.isNotEmpty() == true }; val files = edt { tab(0).files!! }
            edt { files.open("$dir/server") }; wait("folder") { files.path.endsWith("/server") && files.items.isNotEmpty() }; shot("5-files")
            val up = File(dir, "notes.txt").apply { writeText("new") }; val there = File(dir, "server/notes.txt")
            edt { files.upload(listOf(up)) }; wait("replace question") { files.question != null }; shot("6-replace")
            press(KeyEvent.VK_ENTER); assertNotNull(edt { files.question }, "Enter must not replace a file")
            press(KeyEvent.VK_ESCAPE); wait("not replaced") { files.question == null }; assertEquals("old", there.readText())
            run("d")
            edt { files.upload(listOf(up)) }; wait("replace question") { files.question != null }; edt { files.answer(true) }; wait("replaced") { files.transfers.isEmpty() && there.readText() == "new" }

            // Tabs with the keyboard. The second connection knows the key.
            press(KeyEvent.VK_CONTROL, KeyEvent.VK_T); wait("vault") { app.active == null }
            type("cloud"); press(KeyEvent.VK_ENTER); press(KeyEvent.VK_ENTER); wait("second tab") { app.tabs.size == 2 && up(1) }
            Thread.sleep(700); run("e"); click(side(2), 76); shot("7-forwards")
            press(KeyEvent.VK_CONTROL, KeyEvent.VK_TAB); wait("around") { app.active == null }
            press(KeyEvent.VK_CONTROL, KeyEvent.VK_SHIFT, KeyEvent.VK_TAB); wait("back") { app.active === app.tabs[1] }
            press(KeyEvent.VK_CONTROL, KeyEvent.VK_W); wait("close question") { app.closing != null }; shot("8-close")
            press(KeyEvent.VK_ENTER); wait("closed") { app.tabs.size == 1 && app.active === app.tabs[0] }
            run("f")
            // The same with the mouse only.
            click(325, 27); wait("new tab") { app.active == null }; Thread.sleep(200); click(1195, 301); wait("third connection") { app.tabs.size == 2 && up(1) }
            Thread.sleep(700); run("f2"); click(248, 27); wait("first tab") { app.active === app.tabs[0] }; run("f3"); edt { app.closeNow(app.tabs[1]) }; run("f4")

            // The shell gets the new size, also of a bigger font.
            val before = edt { tab(0).view.columns.value }
            edt { window.setSize(1100, 700) }; wait("narrower") { tab(0).view.columns.value < before }
            edt { window.setSize(1280, 800) }; wait("as before") { tab(0).view.columns.value == before }
            edt { Vault.update { it.copy(settings = it.settings.copy(fontSize = 20)) } }; wait("bigger font") { tab(0).view.columns.value < before }
            type("stty size > $dir/size"); press(KeyEvent.VK_ENTER)
            wait("size on the server") { File(dir, "size").takeIf { it.exists() }?.readText()?.trim() == tab(0).view.let { "${it.rows.value} ${it.columns.value}" } }
            edt { Vault.update { it.copy(settings = it.settings.copy(fontSize = 14)) } }

            // The shell ends, and the tab connects again.
            Thread.sleep(300); type("exit"); press(KeyEvent.VK_ENTER); wait("ended") { tab(0).session.status.value == SessionStatus.DISCONNECTED }; shot("9-ended")
            edt { app.reconnect(tab(0)) }; wait("connected again") { up(0) }; Thread.sleep(700); run("g")

            // Adding a second key: logs in with the first one, then checks the login with the new one.
            edt { app.installing = Vault.s.hosts[0] to Vault.s.keys[1] }; Thread.sleep(500); shot("10-add-key")
            press(KeyEvent.VK_ENTER); wait("key added") { Vault.s.hosts[0].keyId == Vault.s.keys[1].id }; shot("11-key-added")
            assertContains(File(dir, "home/.ssh/authorized_keys").readText(), Vault.s.keys[1].publicKey.split(' ')[1])
            press(KeyEvent.VK_ENTER); wait("dialog gone") { app.installing == null }
            run("h"); edt { app.reconnect(tab(0)) }; wait("connected with the new key") { up(0) }

            // The other pages.
            Page.entries.forEach { p -> edt { app.show(p) }; shot("page-${p.name.lowercase()}") }
            // Closing the window asks too, and then ends every connection.
            press(KeyEvent.VK_ALT, KeyEvent.VK_F4); wait("quit question") { app.quitting }; shot("12-quit")
            press(KeyEvent.VK_ENTER); wait("window gone") { Window.getWindows().none { it is java.awt.Frame && it.isShowing } }; assertEquals(0, app.tabs.size)
        } finally { server.close(); SyncCenter.close(); dir.deleteRecursively() }
    }

    private fun start() {
        thread(isDaemon = true) { application(exitProcessOnExit = false) { app = remember { App().also { HostKeys.asker = it.hostKeys } }; AppWindow(app) { app.closeAll(); exitApplication() } } }
        val end = System.nanoTime() + 20_000_000_000; while (Window.getWindows().none { it.isShowing }) { check(System.nanoTime() < end) { "no window" }; Thread.sleep(50) }
        Thread.sleep(1500)
    }

    /** A remote desktop in the real window: the menu, the real keyboard and mouse, another window, the taskbar and the whole screen. */
    @Test fun desktop() {
        val sshd = System.getenv("NETSSH_SSHD"); assumeTrue("NETSSH_SSHD not set", sshd != null); assumeFalse("needs a display", GraphicsEnvironment.isHeadless())
        val dir = Files.createTempDirectory("netssh-window").toFile(); root = dir; val server = LocalSshd(sshd!!, File(dir, "sshd")); val d = FakeDesktop(FakeDesktop.sample())
        try {
            val home = File(dir, "app"); Secrets.init(home, protectorFor(home)); Vault.init(home); SyncCenter.init(home); sample(server); Vault.upsertHost(Vault.s.hosts[0].copy(desktopPort = d.port)); HostKeys.asker = HostKeyAsker { true }
            start(); HostKeys.asker = HostKeyAsker { true }
            click(600, 300, InputEvent.BUTTON3_DOWN_MASK); Thread.sleep(300); shot("desktop-1-menu"); click(640, 353); wait("the desktop") { model?.state == DesktopModel.State.OPEN && model?.delay != null }; Thread.sleep(300); shot("desktop-2-view-only")
            click(700, 400); type("no"); assertEquals(listOf(), d.all())
            click(78, 69); wait("control") { model!!.ready }; click(640, 420); d.all(); type("aB$"); val typed = d.all().filter { it.startsWith("key") }
            assertEquals(listOf("key 97 down", "key 97 up", "key 65505 down", "key 66 down", "key 66 up", "key 65505 up", "key 65505 down", "key 36 down", "key 36 up", "key 65505 up"), typed)
            for (k in listOf(KeyEvent.VK_W, KeyEvent.VK_T)) { press(KeyEvent.VK_CONTROL, k); assertEquals(listOf("key 65507 down", "key ${k + 32} down", "key ${k + 32} up", "key 65507 up"), d.all().filter { it.startsWith("key") }) }
            press(KeyEvent.VK_CONTROL, KeyEvent.VK_TAB); assertEquals(4, d.all().size); assertEquals(1, app.tabs.size); assertNotNull(app.active)
            for ((n, bit) in listOf(1 to " 16", -1 to " 8")) { robot.mouseWheel(n); assertEquals(1, d.all().count { it.endsWith(bit) }, "one notch") }
            robot.keyPress(KeyEvent.VK_SHIFT); robot.mouseWheel(1); robot.keyRelease(KeyEvent.VK_SHIFT); assertEquals(1, d.all().count { it.endsWith(" 16") }, "the desktop has the Shift key and turns the wheel itself")
            click(235, 69); Thread.sleep(300); shot("desktop-3-control"); press(KeyEvent.VK_ESCAPE); Thread.sleep(200); assertEquals(listOf(), d.all().filter { it.startsWith("key") }, "Esc closes the menu"); type("x"); assertEquals(2, d.all().filter { it.startsWith("key") }.size, "the keyboard is back")

            // A press whose end never came: the next move of the mouse shows that the key is up.
            edt { model!!.keys.event(KeyEvent(window, KeyEvent.KEY_PRESSED, System.currentTimeMillis(), InputEvent.SHIFT_DOWN_MASK, KeyEvent.VK_SHIFT, KeyEvent.CHAR_UNDEFINED, KeyEvent.KEY_LOCATION_LEFT)) }; Thread.sleep(200)
            edt { window.locationOnScreen }.let { robot.mouseMove(it.x + 650, it.y + 430) }; assertEquals(listOf("key 65505 down", "key 65505 up"), d.all().filter { it.startsWith("key") })

            // Another window takes the keyboard while a key and a button are down.
            robot.keyPress(KeyEvent.VK_SHIFT); val at = edt { window.locationOnScreen }; robot.mouseMove(at.x + 640, at.y + 420); robot.mousePress(InputEvent.BUTTON1_DOWN_MASK); d.all()
            val other = edt { java.awt.Frame("other").apply { setBounds(0, 0, 200, 100); isVisible = true; toFront(); requestFocus() } }; wait("the other window") { other.isFocused }
            d.all().let { a -> assertTrue("key 65505 up" in a && a.last { it.startsWith("mouse") }.endsWith(" 0"), "$a") }; robot.mouseRelease(InputEvent.BUTTON1_DOWN_MASK); robot.keyRelease(KeyEvent.VK_SHIFT); type("z"); assertEquals(listOf(), d.all().filter { it.startsWith("key") })
            edt { other.dispose() }; click(640, 420); wait("back") { window.isFocused }; d.all(); type("y"); assertEquals(2, d.all().filter { it.startsWith("key") }.size)

            val frame = edt { window as java.awt.Frame }; edt { frame.extendedState = java.awt.Frame.ICONIFIED }; wait("in the taskbar") { !model!!.client!!.watching }; edt { frame.extendedState = java.awt.Frame.NORMAL; frame.toFront() }; wait("back again") { model!!.client!!.watching }; Thread.sleep(500)

            val screen = edt { window.graphicsConfiguration.bounds.size }; val normal = edt { window.size }; assertNotEquals(screen, normal)
            press(KeyEvent.VK_CONTROL, KeyEvent.VK_ALT, KeyEvent.VK_ENTER); wait("the whole screen") { window.size == screen }; Thread.sleep(700); shot("desktop-4-full"); assertTrue(app.fullScreen)
            click(1200, 800); d.all(); type("f"); assertEquals(2, d.all().filter { it.startsWith("key") }.size); Thread.sleep(3_500); shot("desktop-5-full-handle")
            press(KeyEvent.VK_CONTROL, KeyEvent.VK_ALT, KeyEvent.VK_ENTER); wait("a window again") { window.size == normal }; Thread.sleep(500); shot("desktop-6-after"); assertFalse(app.fullScreen)
            edt { app.fullScreen = true }; wait("the whole screen") { window.size == screen }; Thread.sleep(700); edt { (window as androidx.compose.ui.awt.ComposeWindow).placement = androidx.compose.ui.window.WindowPlacement.Floating }; wait("ended from outside") { !app.fullScreen }; Thread.sleep(500)
            edt { Secrets.set(Vault.s.hosts[0].desktopAccount, "${d.port}\nvnc\n\nx"); app.editing = Vault.s.hosts[0].copy(desktopPort = null) }; Thread.sleep(600); shot("desktop-7-settings"); press(KeyEvent.VK_ESCAPE); wait("closed") { app.editing == null }
            Thread.sleep(200); d.all(); type("g"); assertEquals(listOf("key 103 down", "key 103 up"), d.all().filter { it.startsWith("key") }, "after a dialog too")
            press(KeyEvent.VK_ALT, KeyEvent.VK_F4); wait("window gone") { Window.getWindows().none { it is java.awt.Frame && it.isShowing } }; assertEquals(0, app.tabs.size)
        } finally { d.close(); server.close(); SyncCenter.close(); HostKeys.asker = HostKeyAsker { false }; dir.deleteRecursively() }
    }
    private val model get() = (app.active as? DesktopTab)?.model

    private fun tab(i: Int) = app.tabs[i] as Tab
    private fun up(i: Int) = tab(i).session.status.value == SessionStatus.CONNECTED
    /** The middle of a tab of the side panel. */
    private fun side(i: Int) = edt { window.width } - 224 + i * 84
    /** Proves that the terminal has the keyboard and what is typed arrives in the shell: it makes a file. After a click or a closed dialog the keyboard comes about 0.1 s later. */
    private fun run(name: String) { wait("the terminal has the keyboard ($name)") { KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner?.let { SwingUtilities.isDescendingFrom(it, app.deck.panel) } == true }; type("touch $root/$name"); press(KeyEvent.VK_ENTER); wait("the shell runs what was typed ($name)") { File(root, name).exists() } }

    private fun type(s: String) = s.forEach(::type)
    private fun type(c: Char) {
        val shift = c in "$(*)_+{}:\"|<>?" || c.isUpperCase()
        val code = when (c) { '$' -> KeyEvent.VK_4; '(' -> KeyEvent.VK_9; ')' -> KeyEvent.VK_0; '*' -> KeyEvent.VK_8; '-' -> KeyEvent.VK_MINUS; ' ' -> KeyEvent.VK_SPACE; '/' -> KeyEvent.VK_SLASH; '.' -> KeyEvent.VK_PERIOD; else -> KeyEvent.getExtendedKeyCodeForChar(c.code) }
        if (shift) robot.keyPress(KeyEvent.VK_SHIFT); robot.keyPress(code); robot.keyRelease(code); if (shift) robot.keyRelease(KeyEvent.VK_SHIFT)
    }
}

/** Sample hosts. The first one is the server of this test. */
internal fun sample(server: LocalSshd) {
    val laptop = SshKey(label = "laptop", type = "ED25519", publicKey = server.key.publicKey); Secrets.set(laptop.secretAccount, server.key.privatePem)
    val others = listOf("deploy", "work").map { n -> val g = KeyGen.ed25519(n); SshKey(label = n, type = "ED25519", publicKey = g.publicKey).also { Secrets.set(it.secretAccount, g.privatePem) } }
    val hosts = listOf(Host(label = "Cloud PC", hostname = "127.0.0.1", port = server.port, username = System.getProperty("user.name"), group = "Servers", keyId = laptop.id),
        Host(label = "Web Server", hostname = "web.example.com", port = 2222, username = "deploy", group = "Servers", keyId = others[0].id), Host(label = "Raspberry Pi", hostname = "pi.local", username = "pi", group = "Home"),
        Host(label = "Home Router", hostname = "192.168.1.1", username = "admin", group = "Home"), Host(label = "Build Box", hostname = "10.0.0.42", username = "ci", group = "Work", keyId = others[1].id))
    Vault.update { it.copy(hosts = hosts, keys = listOf(laptop) + others, settings = Settings(fontSize = 14, theme = "Classic"),
        snippets = listOf("Disk usage" to "df -h", "System update" to "sudo apt update && sudo apt upgrade -y", "Top processes" to "ps aux --sort=-%cpu | head", "Restart service" to "sudo systemctl restart {{SERVICE}}").map { (n, s) -> Snippet(name = n, script = s) },
        forwards = listOf(PortForward(label = "Web admin", hostId = hosts[0].id, localPort = 18080, remoteHost = "127.0.0.1", remotePort = 80), PortForward(label = "Database", hostId = hosts[1].id, localPort = 15432, remoteHost = "127.0.0.1", remotePort = 5432, enabled = false))) }
}

/** OpenSSH for one test: key login for this user, SFTP, and nothing left behind. */
class LocalSshd(sshd: String, private val dir: File) : AutoCloseable {
    val key = KeyGen.ed25519("test"); val port = ServerSocket(0).use { it.localPort }
    private val process: Process
    init {
        dir.mkdirs(); File(dir, "../home").mkdir()   // not the home folder of this user: the test adds a key there
        check(ProcessBuilder("ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-f", "$dir/host").start().waitFor() == 0)
        File(dir, "authorized").writeText(key.publicKey + "\n")
        val config = File(dir, "config").apply { writeText("Port $port\nListenAddress 127.0.0.1\nHostKey $dir/host\nAuthorizedKeysFile $dir/authorized $dir/../home/.ssh/authorized_keys\nSetEnv HOME=$dir/../home\nPasswordAuthentication no\nPermitRootLogin yes\nStrictModes no\nPidFile none\nSubsystem sftp internal-sftp\n") }
        process = ProcessBuilder(sshd, "-D", "-e", "-f", config.path).redirectErrorStream(true).redirectOutput(File(dir, "log")).start()
        val end = System.nanoTime() + 5_000_000_000; while (runCatching { Socket("127.0.0.1", port).close() }.isFailure) { check(System.nanoTime() < end) { File(dir, "log").readText() }; Thread.sleep(50) }
    }
    override fun close() { process.destroy(); process.waitFor() }
}
