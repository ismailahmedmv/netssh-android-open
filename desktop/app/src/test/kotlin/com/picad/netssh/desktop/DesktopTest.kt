@file:OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
package com.picad.netssh.desktop

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.NativeClipboard
import androidx.compose.ui.platform.asAwtTransferable
import androidx.compose.ui.test.*
import com.picad.netssh.*
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.net.ServerSocket
import java.awt.event.InputEvent
import java.awt.event.KeyEvent as AwtKey
import javax.swing.JPanel
import javax.swing.SwingUtilities
import kotlin.test.*

/** The tab of a remote desktop against a pretend VNC server, through a real SSH connection. */
class DesktopTest : PageTest() {
    private val ssh = ForwardingServer(); private val open = mutableListOf<AutoCloseable>(ssh)
    private val clip = object : Clipboard { var text: String? = null
        override suspend fun getClipEntry() = text?.let { ClipEntry(StringSelection(it)) }
        override suspend fun setClipEntry(clipEntry: ClipEntry?) { text = clipEntry?.asAwtTransferable?.getTransferData(DataFlavor.stringFlavor) as String? }
        override val nativeClipboard: NativeClipboard get() = error("not used") }

    @BeforeTest fun trust() { app.desktops = true; HostKeys.asker = HostKeyAsker { true } }
    @AfterTest fun end() { ui { app.closeAll() }; open.asReversed().forEach { it.close() }; HostKeys.asker = HostKeyAsker { false } }

    private fun <T> ui(f: () -> T): T { var r: Result<T>? = null; SwingUtilities.invokeAndWait { r = runCatching(f) }; return r!!.getOrThrow() }
    private fun desktop(w: Int = 800, h: Int = 400, password: String? = null, mac: Boolean = false) = FakeDesktop(FakeDesktop.plain(w, h), password, mac).also { open += it }
    private fun host(d: FakeDesktop?, viewOnly: Boolean? = null, label: String = "Cloud PC") = Host(label = label, hostname = "127.0.0.1", port = ssh.port, username = "u", desktopPort = d?.port ?: ServerSocket(0).use { it.localPort }, desktopViewOnly = viewOnly).also { Secrets.set(it.passwordAccount, "pw"); Vault.upsertHost(it) }

    /** What the window shows under its title bar, with its shortcuts. */
    private fun window(w: Int = 1280, h: Int = 756, test: DesktopComposeUiTest.() -> Unit) = runDesktopComposeUiTest(w, h) {
        setContent { CompositionLocalProvider(LocalOverlays provides app.overlays, LocalClipboard provides clip) {
            Box(Modifier.fillMaxSize().onPreviewKeyEvent { e -> e.type == KeyEventType.KeyDown && app.overlays.value == 0 && app.key(e.key.nativeKeyCode, e.isCtrlPressed && !e.isAltPressed, e.isShiftPressed) }) {
                when (val t = app.active) { is DesktopTab -> androidx.compose.runtime.key(t.id) { DesktopScreen(app, t.model) }; else -> VaultScreen(app) }
            }
            Dialogs(app) {}
        } }
        waitForIdle(); test()
    }
    private fun DesktopComposeUiTest.until(what: String, ok: () -> Boolean) = waitUntil(what, 15_000) { ui(ok) }   // there, so that what belongs together has happened
    private val m get() = (app.active as DesktopTab).model
    private fun DesktopComposeUiTest.opened(h: Host): DesktopModel { ui { app.openDesktop(h) }; until("open: ${m.problem}") { m.state == DesktopModel.State.OPEN }; waitForIdle(); return m }
    private fun DesktopComposeUiTest.click(text: String) { onNode(hasText(text) and hasClickAction() and isEnabled()).performClick(); waitForIdle() }
    private fun DesktopComposeUiTest.shows(vararg text: String) = text.forEach { assertTrue(onAllNodesWithText(it, substring = true).fetchSemanticsNodes().isNotEmpty(), "\"$it\" isn't shown") }
    private val DesktopComposeUiTest.picture get() = onNodeWithContentDescription("Desktop of Cloud PC")
    private val source = JPanel()
    private fun DesktopComposeUiTest.key(code: Int, down: Boolean, c: Char = AwtKey.CHAR_UNDEFINED, mods: Int = 0) {
        val loc = if (code == AwtKey.VK_CONTROL || code == AwtKey.VK_SHIFT || code == AwtKey.VK_ALT) AwtKey.KEY_LOCATION_LEFT else AwtKey.KEY_LOCATION_STANDARD
        val awt = AwtKey(source, if (down) AwtKey.KEY_PRESSED else AwtKey.KEY_RELEASED, System.currentTimeMillis(), mods, code, c, loc); fun on(x: Int) = mods and x != 0
        onAllNodes(isRoot()).onLast().performKeyPress(KeyEvent(Key(code), if (down) KeyEventType.KeyDown else KeyEventType.KeyUp, 0, on(InputEvent.CTRL_DOWN_MASK), false, on(InputEvent.ALT_DOWN_MASK), on(InputEvent.SHIFT_DOWN_MASK), awt)); waitForIdle()
    }

    @Test fun theMenuOpensATab() { val d = desktop(); val h = host(d); window {
        shows("Right-click for Desktop, Edit"); onNode(hasText(h.title) and hasText(h.address)).performMouseInput { rightClick() }; waitForIdle()
        val items = listOf("Connect", "Desktop", "SFTP", "Edit", "Duplicate", "Add SSH key to server", "Delete").map { t -> onAllNodes(hasText(t) and hasClickAction() and !hasContentDescription("Connect to", true)).onLast().fetchSemanticsNode().positionInRoot.y }
        assertEquals(items.sorted(), items); shot("desktop-menu"); click("Desktop")
        assertEquals(1, app.tabs.size); until("open") { m.state == DesktopModel.State.OPEN }; assertEquals(0, app.connected.size)
        shows("Take control", "View only: you are watching. Your mouse and keys are not sent.", "VNC over SSH · 800×400"); until("delay") { m.delay != null }; shows("ms · encrypted"); shot("desktop-view-only")
    } }

    @Test fun viewOnlySendsNothing() { val d = desktop(); window {
        opened(host(d)); picture.performMouseInput { moveTo(center); click(center); rightClick(center); scroll(3f) }; key(AwtKey.VK_A, true, 'a'); key(AwtKey.VK_A, false)
        onNode(hasText("Keys") and hasClickAction()).assertIsNotEnabled(); click("Clipboard"); onNode(hasText("Send my clipboard to Cloud PC") and hasClickAction()).assertIsNotEnabled(); onNode(hasText("Copy the desktop's text") and hasClickAction()).assertIsNotEnabled()
        assertEquals(listOf(), d.all())
        // The window's shortcuts belong to the app.
        key(AwtKey.VK_CONTROL, true, mods = InputEvent.CTRL_DOWN_MASK); onAllNodes(isRoot()).onLast().performKeyInput { pressKey(Key.Escape) }; waitForIdle(); key(AwtKey.VK_W, true, '\u0017', InputEvent.CTRL_DOWN_MASK); assertEquals(0, app.tabs.size); assertEquals(listOf(), d.all())
    } }

    @Test fun controlSendsEverything() { val d = desktop(); window {
        opened(host(d)); click("Take control"); shows("In control: your mouse, scrolling and keys go to Cloud PC.", "Back to view only"); d.all()
        // The picture is 1280 wide, 1.6 times as large, and in the middle.
        val top = (picture.fetchSemanticsNode().size.height - 640) / 2f; fun at(x: Int, y: Int) = Offset(x * 1.6f + .8f, top + y * 1.6f + .8f)
        picture.performMouseInput { moveTo(at(100, 50)) }; assertEquals("mouse 100 50 0", d.all().last())
        picture.performMouseInput { press(); moveTo(at(120, 60)); release() }; assertEquals(listOf("mouse 100 50 1", "mouse 120 60 1", "mouse 120 60 0"), d.all().distinct())
        picture.performMouseInput { press(MouseButton.Secondary); release(MouseButton.Secondary); press(MouseButton.Tertiary); release(MouseButton.Tertiary) }; assertEquals(listOf(4, 0, 2, 0).map { "mouse 120 60 $it" }, d.all())
        picture.performMouseInput { scroll(2f) }; assertEquals(listOf(0, 16, 0, 16, 0).map { "mouse 120 60 $it" }, d.all()); picture.performMouseInput { scroll(-1f) }; assertEquals(listOf(0, 8, 0).map { "mouse 120 60 $it" }, d.all())
        picture.performMouseInput { scroll(1f, ScrollWheel.Horizontal) }; assertEquals(listOf(0, 64, 0).map { "mouse 120 60 $it" }, d.all()); picture.performMouseInput { scroll(.5f) }; assertEquals(listOf(), d.all()); picture.performMouseInput { scroll(.5f) }; assertEquals(3, d.all().size)
        picture.performMouseInput { moveTo(Offset(5f, 2f)); press(); release() }; assertEquals(listOf("mouse 3 0 0"), d.all().distinct(), "a click beside the picture isn't one")
        // Ctrl+W and Ctrl+Tab go to the desktop, and the tab stays.
        val ctrl = InputEvent.CTRL_DOWN_MASK
        key(AwtKey.VK_CONTROL, true, mods = ctrl); key(AwtKey.VK_W, true, '\u0017', ctrl); key(AwtKey.VK_W, false, mods = ctrl); key(AwtKey.VK_TAB, true, '\t', ctrl); key(AwtKey.VK_TAB, false, mods = ctrl); key(AwtKey.VK_CONTROL, false)
        assertEquals(listOf("key 65507 down", "key 119 down", "key 119 up", "key 65289 down", "key 65289 up", "key 65507 up"), d.all()); assertEquals(1, app.tabs.size); assertNotNull(app.active)
        for ((item, want) in listOf("Send Ctrl+Alt+Del" to listOf(65507, 65513, 65535, 65535, 65513, 65507), "Send Alt+Tab" to listOf(65513, 65289, 65289, 65513), "Send the Windows key" to listOf(65515, 65515), "Send Print Screen" to listOf(65377, 65377))) {
            click("Keys"); if (item.endsWith("Del")) shot("desktop-control"); click(item); assertEquals(want, d.all().filter { it.startsWith("key") }.map { it.split(' ')[1].toInt() }, item) }
        // After the menu, the keyboard is back at the desktop.
        key(AwtKey.VK_B, true, 'b'); assertEquals("key 98 down", d.next()); click("Back to view only"); assertEquals(listOf("key 98 up"), d.all().filter { it.startsWith("key") }); shows("View only: you are watching")
        key(AwtKey.VK_C, true, 'c'); picture.performMouseInput { moveTo(center); click() }; assertEquals(listOf(), d.all())
    } }

    @Test fun letsGo() { val d = desktop(); window {
        opened(host(d, viewOnly = false)); shows("In control"); val t = app.active!!
        fun hold() { picture.performMouseInput { moveTo(center); press() }; key(AwtKey.VK_SHIFT, true, mods = InputEvent.SHIFT_DOWN_MASK); key(AwtKey.VK_A, true, 'A', InputEvent.SHIFT_DOWN_MASK); assertTrue(d.all().containsAll(listOf("key 65505 down", "key 65 down"))) }
        fun free(why: String) { val a = d.all(); assertTrue(a.containsAll(listOf("key 65505 up", "key 65 up")) && a.last { it.startsWith("mouse") }.endsWith(" 0"), "$why: $a") }
        hold(); ui { app.select(null) }; waitForIdle(); free("another tab"); val asked = d.asked; assertFalse(m(t).let { it.client!!.watching }, "no pictures while nobody looks")
        d.part(0, 0, 10, 10); Thread.sleep(300); assertTrue(d.asked <= asked + 1); ui { app.select(t) }; waitForIdle(); assertTrue(m.client!!.watching)
        picture.performMouseInput { moveBy(Offset(3f, 0f)) }; assertTrue(d.all().none { it.endsWith(" 1") }, "a button that is still down isn't pressed again"); picture.performMouseInput { release() }; d.all()
        hold(); ui { app.away() }; free("the window lost the keyboard"); picture.performMouseInput { release() }; d.all()
        hold(); ui { app.minimized = true }; free("minimized"); assertFalse(m.client!!.watching); ui { app.minimized = false }; assertTrue(m.client!!.watching); picture.performMouseInput { release() }; d.all()
        hold(); onNodeWithText("Quality: Auto").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick); waitForIdle(); free("a menu"); picture.performMouseInput { release() }; onAllNodes(isRoot()).onLast().performKeyInput { pressKey(Key.Escape) }; waitForIdle(); d.all()
        hold(); ui { app.close(t) }; waitForIdle(); free("the tab was closed"); assertEquals(0, app.tabs.size)
    } }
    private fun m(t: OpenTab) = (t as DesktopTab).model

    @Test fun clipboard() { val d = desktop(); window {
        opened(host(d, viewOnly = false)); clip.text = "from here"; d.copied("from there"); until("text") { m.copied != null }; assertEquals("from here", clip.text, "only on a click"); assertEquals(listOf(), d.all())
        click("Clipboard"); shot("desktop-clipboard"); click("Send my clipboard to Cloud PC"); assertTrue("text from here" in d.all()); click("Clipboard"); click("Copy the desktop's text"); until("copied") { clip.text == "from there" }
        clip.text = null; d.all(); click("Clipboard"); click("Send my clipboard to Cloud PC"); shows("There is no text on the clipboard"); click("OK"); assertEquals(listOf(), d.all().filter { it.startsWith("text") })
    } }

    @Test fun passwordIsAskedAndRemembered() { val d = desktop(password = "right123"); val h = host(d); window {
        ui { app.openDesktop(h) }; until("question") { m.question != null }; waitForIdle(); shows("Password for the desktop of Cloud PC", "port ${d.port}", "Connecting to Cloud PC…"); shot("desktop-password"); onNode(hasText("Connect") and hasClickAction()).assertIsNotEnabled()
        val field = onNodeWithContentDescription("Desktop password"); field.assertIsFocused(); field.performTextInput("wrong"); click("Remember the password on this PC"); click("Connect")
        until("asked again") { m.question?.from?.refused == true }; waitForIdle(); shows("didn't accept that password"); shot("desktop-password-refused"); assertNull(Secrets.get(h.desktopAccount), "only a password that worked is saved")
        onNodeWithContentDescription("Desktop password").performTextInput("right123"); click("Remember the password on this PC"); onNodeWithContentDescription("Desktop password").requestFocus(); onAllNodes(isRoot()).onLast().performKeyInput { pressKey(Key.Enter) }
        until("open") { m.state == DesktopModel.State.OPEN }; assertEquals("${d.port}\nvnc\n\nright123", Secrets.get(h.desktopAccount)); assertFalse(Secrets.onChange != null)
        // The next time it isn't asked, in a new tab too. Another port never gets it.
        ui { app.closeNow(app.active!!) }; waitForIdle(); opened(h); assertNull(m.question); ui { app.closeNow(app.active!!) }; waitForIdle()
        val other = desktop(password = "right123"); val h2 = h.copy(desktopPort = other.port); ui { Vault.upsertHost(h2); app.openDesktop(h2) }; until("asked for the other port") { m.question != null }; waitForIdle()
        click("Cancel"); assertEquals(0, app.tabs.size)
    } }

    @Test fun aTypedPasswordStaysWithItsServer() { val d = desktop(password = "right123"); val h = host(d); window {
        ui { app.openDesktop(h) }; until("question") { m.question != null }; waitForIdle(); onNodeWithContentDescription("Desktop password").performTextInput("right123"); click("Connect"); until("open") { m.state == DesktopModel.State.OPEN }; assertFalse(Secrets.has(h.desktopAccount))
        d.hangUp(); until("lost") { m.state == DesktopModel.State.ENDED }; waitForIdle(); shows("Connection lost", "closed by the server", "Disconnected"); shot("desktop-lost"); click("Reconnect"); until("open again, without a question") { m.state == DesktopModel.State.OPEN }; assertNull(m.question)
        // The host moves, and the card's Edit Host connects again.
        d.hangUp(); until("lost") { m.state == DesktopModel.State.ENDED }; waitForIdle(); click("Edit Host"); onNodeWithContentDescription("Hostname or IP").performTextReplacement("localhost"); click("Save"); until("asked again") { m.question != null }; assertEquals("localhost", m.host.hostname)
    } }

    @Test fun aMacWantsAName() { val d = desktop(mac = true); val h = host(d); window {
        ui { app.openDesktop(h) }; until("question") { m.question != null }; waitForIdle(); shows("Sign in to the desktop of Cloud PC", "account on that Mac"); onNodeWithContentDescription("Username").assertTextEquals("u"); shot("desktop-mac")
        onNodeWithContentDescription("Username").performTextReplacement("me"); onNodeWithContentDescription("Password").performTextInput("pw"); click("Remember the password on this PC"); click("Connect"); until("open") { m.state == DesktopModel.State.OPEN }; assertEquals("${d.port}\nmac\nme\npw", Secrets.get(h.desktopAccount))
    } }

    @Test fun saysWhyItIsntOpen() { val h = host(null); window {
        ui { app.openDesktop(h) }; waitForIdle(); shows("Connecting to Cloud PC…"); until("ended") { m.state == DesktopModel.State.ENDED }; waitForIdle(); shows("Couldn't open the desktop", "No desktop is shared on this server"); shot("desktop-failed"); assertEquals(SessionStatus.DISCONNECTED, m.status)
        onNode(hasText("Take control") and hasClickAction()).assertIsNotEnabled(); click("Close"); assertEquals(0, app.tabs.size)
        Secrets.set(h.passwordAccount, "bad"); ui { app.openDesktop(h) }; until("ended") { m.state == DesktopModel.State.ENDED }; assertEquals("Login failed. Check the username and password.", m.problem)
    } }

    /** As the terminal: an unknown server needs a click, and closing the tab takes the question back. */
    @Test fun anUnknownServerIsAsked() { val d = desktop(); val h = host(d); HostKeys.asker = app.hostKeys; window {
        ui { app.openDesktop(h) }; until("question") { app.questions.size == 1 }; ui { app.close(app.active!!) }; until("gone") { app.questions.isEmpty() }; assertEquals(0, app.tabs.size)
        ui { app.openDesktop(h) }; until("question") { app.questions.size == 1 }; waitForIdle(); shows("for the first time?"); Thread.sleep(700); click("Trust and connect"); until("open") { m.state == DesktopModel.State.OPEN }; assertEquals(1, Vault.s.knownHosts.size)
    } }

    @Test fun exposedDesktop() { val d = desktop(); window { opened(host(d)); ui { m.exposed = true }; waitForIdle(); shows("Anyone on the internet can reach this desktop without SSH"); shot("desktop-exposed"); click("OK"); onAllNodesWithText("Anyone on", true).assertCountEquals(0) } }

    /** A button takes the keyboard when it is clicked, and some go away with it. */
    @Test fun theKeyboardComesBack() { val d = desktop(); window {
        opened(host(d, viewOnly = false)); fun types(after: String) { d.all(); key(AwtKey.VK_A, true, 'a'); key(AwtKey.VK_A, false); assertEquals(listOf("key 97 down", "key 97 up"), d.all(), after) }
        types("opened"); ui { m.exposed = true }; waitForIdle(); click("OK"); types("OK")
        onNodeWithText("Full screen").requestFocus(); waitForIdle(); ui { app.select(app.active) }; waitForIdle(); types("the tab that is open already")
        ui { app.fullScreen = true }; waitForIdle(); picture.performMouseInput { moveTo(center) }; until("small handle") { onAllNodesWithContentDescription("Show the buttons").fetchSemanticsNodes().size == 1 }; waitForIdle()
        onNodeWithContentDescription("Show the buttons").performClick(); waitForIdle(); shows("Exit full screen"); types("the handle")
        val both = InputEvent.CTRL_DOWN_MASK or InputEvent.ALT_DOWN_MASK; key(AwtKey.VK_ENTER, true, '\n', both); assertFalse(app.fullScreen)
        // Held, it repeats.
        repeat(3) { key(AwtKey.VK_ENTER, true, '\n', both); assertFalse(app.fullScreen) }; key(AwtKey.VK_ENTER, false); key(AwtKey.VK_ENTER, true, '\n', both); assertTrue(app.fullScreen)
    } }

    /** After } on a German keyboard, AltGr is often still down. Java says Ctrl and Alt are. */
    @Test fun altGrAndEnterIsEnter() { val d = desktop(); window {
        opened(host(d, viewOnly = false)); ui { m.keys.event(AwtKey(source, AwtKey.KEY_PRESSED, 1_000, 0, AwtKey.VK_CONTROL, AwtKey.CHAR_UNDEFINED, AwtKey.KEY_LOCATION_LEFT)); m.keys.event(AwtKey(source, AwtKey.KEY_PRESSED, 1_001, 0, AwtKey.VK_ALT_GRAPH, AwtKey.CHAR_UNDEFINED, AwtKey.KEY_LOCATION_RIGHT)) }
        d.all(); key(AwtKey.VK_ENTER, true, '\n', InputEvent.CTRL_DOWN_MASK or InputEvent.ALT_DOWN_MASK or InputEvent.ALT_GRAPH_DOWN_MASK); key(AwtKey.VK_ENTER, false); assertFalse(app.fullScreen); assertEquals(listOf("key 65293 down", "key 65293 up"), d.all())
    } }

    @Test fun anotherDesktopIsNotFullScreen() { val d = desktop(); val h = host(d); window {
        opened(h); opened(h); ui { app.fullScreen = true; app.select(app.active) }; assertTrue(app.fullScreen); ui { app.close(app.active!!) }; assertNotNull(app.active); assertFalse(app.fullScreen)
    } }

    @Test fun fullScreen() { val d = desktop(); window {
        opened(host(d)); click("Full screen"); assertTrue(app.fullScreen); shows("Exit full screen"); onAllNodesWithText("View only: you", true).assertCountEquals(0); shot("desktop-full"); click("Exit full screen (Ctrl+Alt+Enter)"); assertFalse(app.fullScreen)
        click("Full screen"); onAllNodes(isRoot()).onLast().performKeyInput { pressKey(Key.Escape) }; waitForIdle(); assertFalse(app.fullScreen)
        click("Take control"); d.all(); val both = InputEvent.CTRL_DOWN_MASK or InputEvent.ALT_DOWN_MASK
        for (on in listOf(true, false)) { key(AwtKey.VK_CONTROL, true, mods = InputEvent.CTRL_DOWN_MASK); key(AwtKey.VK_ALT, true, mods = both); key(AwtKey.VK_ENTER, true, '\n', both); assertEquals(on, app.fullScreen); key(AwtKey.VK_ENTER, false); key(AwtKey.VK_ALT, false); key(AwtKey.VK_CONTROL, false)
            assertEquals(listOf("key 65507 down", "key 65513 down", "key 65513 up", "key 65507 up"), d.all().filter { it.startsWith("key") }) }
        ui { app.fullScreen = true }; waitForIdle(); picture.performMouseInput { moveTo(center) }; until("small handle") { onAllNodesWithContentDescription("Show the buttons").fetchSemanticsNodes().size == 1 }; waitForIdle(); shot("desktop-full-handle")
        onNodeWithContentDescription("Show the buttons").performMouseInput { moveTo(center) }; waitForIdle(); shows("Exit full screen"); key(AwtKey.VK_ESCAPE, true, '\u001b'); assertTrue(app.fullScreen, "Esc belongs to the desktop"); ui { app.select(null) }; assertFalse(app.fullScreen)
    } }

    @Test fun onlyChangedPartsAreCopied() { val d = desktop(1000, 600); window {
        opened(host(d)); until("drawn") { waitForIdle(); m.picture.copies >= 12 }; Thread.sleep(300); waitForIdle(); val before = m.picture.version; val copies = m.picture.copies; Thread.sleep(500); waitForIdle(); assertEquals(before, m.picture.version, "nothing changes, so nothing is drawn")
        fun color() = captureToImage().toAwtImage().let { it.getRGB(it.width / 2, it.height / 2) and 0xffffff }
        assertEquals(0x204060, color()); d.picture { color = java.awt.Color.RED; fillRect(400, 260, 110, 240) }; d.part(400, 260, 110, 240); until("the change") { waitForIdle(); m.picture.copies > copies }; waitForIdle(); assertEquals(0xff0000, color()); assertEquals(copies + 1, m.picture.copies, "one tile of twelve")
    } }

    @Test fun settingsAreStored() { val h = Host(label = "Cloud PC", hostname = "h", username = "u"); Vault.upsertHost(h); Secrets.set(h.desktopAccount, "5901\nvnc\n\nx"); window {
        fun edit() { ui { app.editing = Vault.host(h.id) }; waitForIdle() }; fun port() = onNodeWithContentDescription("Port on the server")
        edit(); shows("REMOTE DESKTOP", "Automatic (5901 or 5900)", "Open as view only", "Forget the desktop's password"); shot("desktop-settings"); click("Save"); assertEquals(h, Vault.host(h.id), "nothing was changed")
        edit(); port().performTextReplacement("99999"); click("Save"); shows("From 1 to 65535."); port().performTextReplacement("5907"); onNodeWithContentDescription("Quality: Auto").performClick(); waitForIdle(); click("High"); onNode(isToggleable() and hasText("Open as view only")).performClick(); onNodeWithText("Forget the desktop's password").performScrollTo(); click("Forget the desktop's password"); shows("removed when you save"); assertTrue(Secrets.has(h.desktopAccount)); click("Save")
        assertEquals(h.copy(desktopPort = 5907, desktopViewOnly = false, desktopQuality = "High"), Vault.host(h.id)); assertFalse(Secrets.has(h.desktopAccount)); assertEquals("5907", DesktopVaultAdapter.snapshot().first["host/${h.id}"]!!["desktopPort"].toString())
        edit(); onAllNodesWithText("Forget the", true).assertCountEquals(0); port().performTextReplacement(""); click("Save"); assertEquals(0, Vault.host(h.id)!!.desktopPort); assertNull(Vault.host(h.id)!!.desktopPortNumber)
        Secrets.set(h.desktopAccount, "x"); Vault.deleteHost(h.id); assertFalse(Secrets.has(h.desktopAccount))
    } }

    /** Real VNC servers, as in RemoteDesktopTest: only with NETSSH_VNC=1, on a Linux computer with tigervnc-standalone-server, x11vnc, xvfb, xterm and xdotool. */
    @Test fun realServers() {
        org.junit.Assume.assumeTrue("NETSSH_VNC not set", System.getenv("NETSSH_VNC") != null)
        for (tiger in listOf(true, false)) {
            val n = 50 + (System.nanoTime() % 900).toInt(); val port = ServerSocket(0).use { it.localPort }; val typed = java.io.File(dir, "typed-$tiger"); val all = mutableListOf<Process>()
            fun run(vararg c: String) = ProcessBuilder(*c).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).apply { environment()["DISPLAY"] = ":$n"; environment()["LC_ALL"] = "C.UTF-8" }.start().also { all += it }   // or xterm types é as Latin-1
            fun mouse() = ProcessBuilder("xdotool", "getmouselocation").apply { environment()["DISPLAY"] = ":$n" }.start().inputStream.bufferedReader().readText()
            try {
                if (tiger) run("Xtigervnc", ":$n", "-rfbport", "$port", "-localhost", "-geometry", "1280x800", "-depth", "24", "-SecurityTypes", "None") else { run("Xvfb", ":$n", "-screen", "0", "1280x800x24"); Thread.sleep(1_500); run("x11vnc", "-display", ":$n", "-localhost", "-rfbport", "$port", "-forever", "-shared", "-noxdamage", "-nopw") }
                Thread.sleep(2_000); run("xterm", "-geometry", "100x40+10+10", "-e", "ls --color=always -la /etc; cat > $typed"); Thread.sleep(1_500)
                window { opened(host(null).copy(desktopPort = port).also(Vault::upsertHost)); Thread.sleep(1_500); click("Take control"); picture.performMouseInput { moveTo(center); press(); release() }; Thread.sleep(300); assertTrue("x:640 y:400" in mouse() || "x:639 y:399" in mouse(), mouse()); picture.performMouseInput { moveTo(center * 0.6f) }
                    for (c in "aB$ ~") { key(AwtKey.getExtendedKeyCodeForChar(c.code), true, c); key(AwtKey.getExtendedKeyCodeForChar(c.code), false) }; key(AwtKey.VK_E, true, 'é'); key(AwtKey.VK_E, false); key(AwtKey.VK_ENTER, true, '\n'); key(AwtKey.VK_ENTER, false)
                    shot("desktop-real-typed"); until("typing: ${typed.takeIf { it.exists() }?.readText()}, mouse ${mouse()}") { typed.length() > 5 }; assertEquals("aB$ ~é", typed.readText().trim()); Thread.sleep(1_000); waitForIdle(); shot("desktop-real-${if (tiger) "tigervnc" else "x11vnc"}"); ui { app.closeAll() } }
            } finally { all.asReversed().forEach { it.destroy(); it.waitFor() } }
        }
    }

    @Test fun jpeg() {
        val p = FakeDesktop.plain(40, 30, 0xff0000); fun bytes(kind: String) = java.io.ByteArrayOutputStream().also { javax.imageio.ImageIO.write(p, kind, it) }.toByteArray()
        desktopJpeg(bytes("jpg"), 40, 30)!!.let { a -> assertEquals(1200, a.size); assertTrue(a.all { it ushr 24 == 255 && (it shr 16 and 255) > 250 && it and 255 < 5 }) }
        assertNull(desktopJpeg(bytes("jpg"), 30, 40)); assertNull(desktopJpeg(bytes("png"), 40, 30)); assertNull(desktopJpeg(ByteArray(50), 40, 30))
    }
}
