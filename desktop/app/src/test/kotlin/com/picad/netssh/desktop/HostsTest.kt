package com.picad.netssh.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import com.picad.netssh.*
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class HostsTest : PageTest() {
    private val laptop = SshKey(label = "laptop", type = "ED25519", publicKey = "ssh-ed25519 AAAA laptop"); private val work = SshKey(label = "work", type = "ssh-rsa", publicKey = "ssh-rsa AAAA work")
    private val deploy = SshKey(label = "deploy", type = "ED25519", publicKey = "ssh-ed25519 AAAA deploy")
    private val cloud = Host(label = "Cloud PC", hostname = "203.0.113.10", username = "admin", group = "Servers", keyId = laptop.id, lastConnected = 7)
    private val web = Host(label = "Web Server", hostname = "web.example.com", port = 2222, username = "deploy", group = "Servers", keyId = deploy.id)
    private val pi = Host(label = "Raspberry Pi", hostname = "pi.local", username = "pi", group = "Home"); private val router = Host(label = "Home Router", hostname = "192.168.1.1", username = "admin", group = "Home")
    private val build = Host(label = "Build Box", hostname = "10.0.0.42", username = "ci", group = "Work", keyId = work.id)

    /** Sample hosts. */
    private fun sample() {
        Vault.update { it.copy(hosts = listOf(cloud, web, pi, router, build), keys = listOf(laptop, deploy, work), snippets = listOf(Snippet("sn", "Disk usage", "df -h")), forwards = listOf(PortForward("f1", "DB", pi.id, 1, "d", 2))) }
        Secrets.set(pi.passwordAccount, "raspberry"); Secrets.set(router.passwordAccount, "secret")
    }
    private fun hosts(test: DesktopComposeUiTest.() -> Unit) = page({ HostsPage(app); app.editing?.let { HostEditor(app, it) { app.editing = null } } }, test)
    private fun editor(h: Host, test: DesktopComposeUiTest.() -> Unit) { app.editing = h; page({ app.editing?.let { HostEditor(app, it) { app.editing = null } } }, test) }

    private fun DesktopComposeUiTest.field(label: String) = onNode(hasContentDescription(label) and hasSetTextAction())
    private fun DesktopComposeUiTest.type(label: String, text: String) { field(label).performTextClearance(); field(label).performTextInput(text); waitForIdle() }
    /** Buttons of the list behind a dialog don't count. */
    private fun DesktopComposeUiTest.click(text: String) { onNode(hasText(text) and hasClickAction() and !hasContentDescription("Connect to", true)).performClick(); waitForIdle() }
    private fun DesktopComposeUiTest.shows(vararg text: String) = text.forEach { assertTrue(onAllNodesWithText(it, substring = true).fetchSemanticsNodes().isNotEmpty(), "\"$it\" isn't shown") }
    private fun DesktopComposeUiTest.hides(vararg text: String) = text.forEach { onAllNodesWithText(it, substring = true).assertCountEquals(0) }
    private fun DesktopComposeUiTest.row(h: Host) = onNode(hasText(h.address) and hasText(h.title))
    private fun DesktopComposeUiTest.pressKey(k: Key, shift: Boolean = false) { waitForIdle(); onAllNodes(isRoot()).onLast().performKeyInput { if (shift) withKeyDown(Key.ShiftLeft) { pressKey(k) } else pressKey(k) }; waitForIdle() }
    private fun DesktopComposeUiTest.selected(h: Host) = row(h).assertIsSelected()

    // ---- Hosts

    @Test fun sampleHosts() { sample(); hosts {
        shot("hosts"); selected(cloud); shows("Servers", "Ungrouped", "0 hosts", "Key: laptop", "Password", "Double-click a host"); hides("No login set", "Show all")
    } }

    @Test fun groups() { sample(); Vault.update { it.copy(groups = mapOf("g1" to "Empty one", "g2" to "Home")) }; hosts {
        click("Home"); shows("Raspberry Pi", "Home Router", "HOME", "Show all"); hides("Cloud PC", "ALL HOSTS"); shot("hosts-group")
        click("New Host"); assertEquals("Home", app.editing!!.group); app.editing = null; waitForIdle()
        click("Home"); shows("Cloud PC", "ALL HOSTS"); click("Empty one"); shows("No hosts in this group."); hides("Double-click"); click("Show all"); shows("Cloud PC")
        click("Ungrouped"); hides("Cloud PC"); Vault.update { s -> s.copy(hosts = s.hosts.map { it.copy(group = "") }, groups = emptyMap()) }; waitForIdle()
        shows("Cloud PC"); hides("GROUPS", "Ungrouped")
    } }

    @Test fun search() { sample(); hosts {
        app.findHosts++; waitForIdle(); field("Search hosts (Ctrl+F)").assertIsFocused().performTextInput("HOME"); waitForIdle()
        shows("Raspberry Pi", "Home Router"); hides("Cloud PC", "GROUPS"); shot("hosts-search")
        type("Search hosts (Ctrl+F)", "web.ex"); shows("Web Server"); hides("Home Router")
        type("Search hosts (Ctrl+F)", "deploy"); shows("Web Server"); type("Search hosts (Ctrl+F)", " build "); shows("Build Box"); hides("Web Server")
        type("Search hosts (Ctrl+F)", "nothing"); shows("No host matches \"nothing\"."); assertEquals(0, app.findHosts)
    } }

    @Test fun keyboard() { sample(); hosts {
        row(cloud).performClick(); pressKey(Key.DirectionDown); selected(web); pressKey(Key.DirectionDown); pressKey(Key.DirectionUp); pressKey(Key.Enter); assertEquals(listOf(web to Side.SNIPPETS), app.connected)
        pressKey(Key.F2); assertEquals(web, app.editing); click("Cancel"); assertNull(app.editing)
        pressKey(Key.F10, shift = true); shows("Delete"); shot("hosts-menu-key"); pressKey(Key.Escape); hides("Delete")
        pressKey(Key.Menu); shows("Delete"); pressKey(Key.Escape)
        pressKey(Key.Delete); shows("Delete Web Server?"); click("Cancel"); assertEquals(5, Vault.s.hosts.size)
        pressKey(Key.DirectionUp); selected(cloud); pressKey(Key.DirectionUp); selected(cloud)
    } }

    @Test fun keysOfButtonsAreNotKeysOfTheList() { sample(); hosts { onNode(hasText("Home") and hasClickAction()).requestFocus(); waitForIdle(); pressKey(Key.Delete); hides("Delete Cloud PC?"); pressKey(Key.Enter); hides("Cloud PC"); assertEquals(0, app.connected.size) } }

    @Test fun mouse() { sample(); hosts {
        row(router).performClick(); selected(router); assertEquals(0, app.connected.size); mainClock.advanceTimeBy(1000)
        row(pi).performMouseInput { doubleClick() }; waitForIdle(); assertEquals(listOf(pi to Side.SNIPPETS), app.connected)
        row(web).performMouseInput { rightClick() }; waitForIdle(); selected(web); shot("hosts-menu"); click("SFTP"); assertEquals(web to Side.SFTP, app.connected.last())
        row(web).performMouseInput { rightClick() }; waitForIdle(); click("Add SSH key to server"); assertEquals<Pair<Host?, SshKey?>?>(web to null, app.installing)
        onNode(hasContentDescription("Connect to Build Box")).performClick(); assertEquals(build to Side.SNIPPETS, app.connected.last()); assertEquals(3, app.connected.size)
    } }

    @Test fun duplicateCopiesThePassword() { sample(); hosts {
        row(pi).performMouseInput { rightClick() }; waitForIdle(); click("Duplicate")
        val copy = Vault.s.hosts.last(); assertEquals(pi.copy(id = copy.id, label = "Raspberry Pi copy"), copy); assertNotEquals(pi.id, copy.id); assertEquals("raspberry", Secrets.get(copy.passwordAccount)); selected(copy)
    } }

    @Test fun deleteAsksFirst() { sample(); hosts {
        row(pi).performMouseInput { rightClick() }; waitForIdle(); click("Delete"); shows("saved password", "port forwards"); shot("hosts-delete")
        click("Cancel"); assertNotNull(Vault.host(pi.id)); pressKey(Key.Delete); click("Delete")
        assertNull(Vault.host(pi.id)); assertFalse(Secrets.has(pi.passwordAccount)); assertEquals(0, Vault.s.forwards.size); assertEquals(listOf(pi.id), Vault.s.deleted); selected(router)
    } }

    @Test fun hundredsOfHosts() {
        Vault.update { it.copy(hosts = List(400) { i -> Host(id = "h$i", label = "Host $i", hostname = "10.0.${i / 250}.${i % 250}", username = "root", group = "Rack ${i % 6}") }) }
        hosts {
            row(Vault.host("h0")!!).performClick(); repeat(30) { pressKey(Key.DirectionDown) }
            row(Vault.host("h30")!!).assertIsSelected().assertIsDisplayed(); onNode(hasText("Hosts") and isHeading()).assertIsDisplayed(); shows("Double-click a host"); shot("hosts-many")
            onNode(hasText("Host 30") and isSelected()).performMouseInput { rightClick() }; waitForIdle(); click("Duplicate"); onNode(hasText("Host 30 copy")).assertIsDisplayed()
        }
    }

    @Test fun nothingYet() = hosts { shows("No hosts yet"); hides("GROUPS", "Double-click"); shot("hosts-empty"); click("New Host"); shows("New Host"); shot("host-new") }

    /** The list must notice a new password: the vault itself doesn't change then. */
    @Test fun loginColumn() { Vault.upsertHost(pi); hosts {
        shows("No login set"); row(pi).performClick(); pressKey(Key.F2); type("Password", "x"); click("Save"); shows("Password"); hides("No login set")
    } }

    // ---- Editor

    @Test fun newHost() { sample(); editor(Host(group = "Home")) {
        shows("New Host", "encrypted with your Windows account"); click("Save"); shows("Enter a valid hostname"); assertEquals(5, Vault.s.hosts.size)
        type("Hostname or IP", "bad host"); type("Port", "70000"); click("Save"); shows("Enter a valid hostname", "From 1 to 65535."); shot("host-problems")
        type("Label", " NAS "); type("Hostname or IP", " nas.local "); type("Port", "2200"); type("Username", " me "); type("Password", " p w ")
        onNode(hasContentDescription("SSH key", true)).performClick(); waitForIdle(); click("work (RSA)"); onNode(hasContentDescription("Jump host", true)).performClick(); waitForIdle(); click("Cloud PC")
        onNode(hasContentDescription("Startup snippet", true)).performClick(); waitForIdle(); click("Disk usage"); onNode(hasContentDescription("Choose a group")).performClick(); waitForIdle(); shot("host-groups"); click("Work"); shot("host-filled")
        field("Username").requestFocus(); pressKey(Key.Enter); assertNull(app.editing)
        val h = Vault.s.hosts.last(); assertEquals(Host(h.id, "NAS", "nas.local", 2200, "me", work.id, cloud.id, "Work", "sn"), h); assertEquals(" p w ", Secrets.get(h.passwordAccount))
    } }

    @Test fun editKeepsTheRest() { sample(); editor(router) {
        shows("Edit Host"); onNode(hasContentDescription("Jump host", true)).performClick(); waitForIdle(); onNode(hasText("Home Router") and hasClickAction() and !hasSetTextAction()).assertDoesNotExist(); pressKey(Key.Escape)
        Vault.update { s -> s.copy(hosts = s.hosts.map { if (it.id == router.id) it.copy(lastConnected = 9) else it }) }
        type("Label", "Router"); click("Save"); assertEquals(router.copy(label = "Router", lastConnected = 9), Vault.host(router.id)); assertEquals("secret", Secrets.get(router.passwordAccount))
        app.editing = router; waitForIdle(); field("Password").performTextClearance(); click("Save"); assertFalse(Secrets.has(router.passwordAccount))
    } }

    @Test fun whatNoLongerExistsBecomesNone() { val h = pi.copy(keyId = "gone", jumpHostId = "gone", startupSnippetId = "gone"); Vault.upsertHost(h); editor(h) {
        shows("None"); click("Save"); assertEquals(pi, Vault.host(pi.id))
    } }

    @Test fun pastedAddress() = editor(Host()) {
        type("Hostname or IP", "ssh://root@[fe80::1]:2222"); field("Label").requestFocus(); waitForIdle()
        field("Hostname or IP").assertTextEquals("fe80::1"); field("Username").assertTextEquals("root"); field("Port").assertTextEquals("2222")
        type("Hostname or IP", "db.local:99999"); click("Save"); shows("Enter a valid hostname")
        type("Hostname or IP", "admin@db.local"); click("Save"); Vault.s.hosts.single().let { assertEquals("admin@db.local:2222", it.address) }
    }

    @Test fun unreadablePasswordIsKept() { Secrets.set(pi.passwordAccount, "old"); Vault.upsertHost(pi)
        // As after an administrator's reset of the Windows password.
        Secrets.init(dir, object : Protector { override fun protect(plain: ByteArray) = plain; override fun unprotect(sealed: ByteArray): ByteArray = if (String(sealed) == "new") sealed else error("no") })
        editor(pi) {
            shows("can't read the saved"); shot("host-unreadable"); type("Label", "Pi"); click("Save"); assertEquals("Pi", Vault.host(pi.id)!!.label); assertTrue(Secrets.unreadable(pi.passwordAccount))
            app.editing = pi; waitForIdle(); type("Password", "new"); hides("can't read the saved"); click("Save"); assertEquals("new", Secrets.get(pi.passwordAccount))
        }
    }

    /** The smallest window. */
    @Test fun editorFits() { sample(); runDesktopComposeUiTest(940, 600) {
        setContent { CompositionLocalProvider(LocalOverlays provides app.overlays) { Box(Modifier.fillMaxSize().background(Ui.page)) { HostEditor(app, pi) {} } } }
        waitForIdle(); shot("host-edit-small"); onNode(hasContentDescription("Startup snippet", true)).assertIsDisplayed(); onNodeWithText("Save").assertIsDisplayed()
    } }

    // ---- Quick Connect

    @Test fun addressesAsTyped() {
        fun ok(user: String, host: String, port: Int?, vararg typed: String) = typed.forEach { assertEquals(Address(user, host, port), parseAddress(it), it) }
        ok("u", "h.com", null, "u@h.com", " u@h.com ", "ssh u@h.com", "SSH  u@h.com", "ssh://u@h.com", "ssh://u@h.com/", "ssh://u:pw@h.com", "u@[h.com]")
        ok("u", "h.com", 2222, "u@h.com:2222", "ssh u@h.com -p 2222", "ssh -p 2222 u@h.com", "ssh -p2222 u@h.com", "u@h.com -p 2222", "ssh://u@h.com:2222/", "u@[h.com]:2222")
        ok("", "h", null, "h", "@h"); ok("", "ssh", null, "ssh"); ok("me@corp.com", "h", null, "me@corp.com@h"); ok("", "192.168.1.1", 22, "192.168.1.1:22")
        ok("u", "fe80::1", null, "u@fe80::1", "u@[fe80::1]", "ssh u@fe80::1"); ok("u", "fe80::1", 22, "u@[fe80::1]:22", "ssh u@fe80::1 -p 22", "ssh://u@[fe80::1]:22"); ok("", "::1", null, "::1", "[::1]"); ok("", "fe80::1%eth0", null, "fe80::1%eth0")
        for (bad in listOf("h:0", "h:65536", "h:x", "h:", "h:-1", "[::1]:x", "h -p", "h -p x", "ssh h -p 99999", "h:99999999999")) assertEquals("The port must be a number from 1 to 65535.", parseAddress(bad).problem, bad)
        for (bad in listOf("", " ", "u@", "a b", "ssh -i key u@h", "ssh u@h uptime", "h/x", "[::1", "[::1]x", "[]", "u@h;id", "::zz", "-v", "ssh://")) assertTrue(parseAddress(bad).problem?.startsWith("Enter an address") == true, bad)
    }

    @Test fun quickConnect() { sample(); hosts {
        click("Quick Connect"); click("Connect"); shows("Enter an address"); type("Address", "nas.local"); click("Connect"); shows("Add your username in front, such as admin@nas.local."); shot("quick-problem")
        type("Address", "ssh root@nas.local -p 2200"); type("Password (optional)", "pw"); hides("Add your username"); shot("quick"); assertEquals(0, app.connected.size)
        pressKey(Key.Enter); hides("user@host:port")
        val h = Vault.s.hosts.last(); assertEquals(Host(h.id, "nas.local", "nas.local", 2200, "root"), h); assertEquals("pw", Secrets.get(h.passwordAccount)); assertEquals(listOf(h to Side.SNIPPETS), app.connected)
        // Saved hosts are used as they are, whatever the case and with or without the username.
        for (typed in listOf("PI.local", "pi@pi.local", "pi@pi.local:22")) { click("Quick Connect"); type("Address", typed); click("Connect"); assertEquals(pi, app.connected.last().first, typed) }
        assertEquals(6, Vault.s.hosts.size); assertEquals("raspberry", Secrets.get(pi.passwordAccount))
        click("Quick Connect"); type("Address", "pi.local"); type("Password (optional)", "x"); shows("Raspberry Pi is in your vault. This password replaces the one saved for it."); shot("quick-replaces"); click("Cancel")
        assertEquals("raspberry", Secrets.get(pi.passwordAccount))
        click("Quick Connect"); type("Address", "root@pi.local"); click("Connect"); assertEquals(7, Vault.s.hosts.size)
        click("Quick Connect"); type("Address", "pi.local"); click("Connect"); shows("Add your username")   // two now
    } }

    // ---- Add SSH key to server

    private fun installer(h: Host?, k: SshKey?, install: (Host, String, String, SshKey) -> KeyInstaller.Installed, test: DesktopComposeUiTest.() -> Unit) { app.installing = h to k; page({ app.installing?.let { (h, k) -> InstallKeyDialog(app, h, k, install) { app.installing = null } } }, test) }

    @Test fun installKey() { sample(); val go = CountDownLatch(1); val asked = mutableListOf<List<Any>>(); installer(pi, work, { h, u, p, k -> go.await(); asked += listOf(h.id, u, p, k.id); KeyInstaller.Installed("Key added.", true) }) {
        shows("Raspberry Pi", "work (RSA)", "Using the saved password"); shot("install"); type("Username", ""); click("Add key"); shows("Enter the username."); type("Username", " root "); click("Add key")
        shows("Adding key…"); shot("install-busy"); pressKey(Key.Enter); click("Cancel"); assertNotNull(app.installing); onNodeWithText("Adding key…").assertIsNotEnabled()
        Vault.update { s -> s.copy(hosts = s.hosts.map { if (it.id == pi.id) it.copy(label = "Pi 5", port = 2022) else it }) }   // sync, meanwhile
        go.countDown(); waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("Key added.").fetchSemanticsNodes().isNotEmpty() }; shot("install-done")
        assertEquals(listOf(listOf<Any>(pi.id, "root", "", work.id)), asked); assertEquals(pi.copy(label = "Pi 5", port = 2022, username = "root", keyId = work.id), Vault.host(pi.id))
        click("Done"); assertNull(app.installing)
    } }

    @Test fun installKeyWithoutUsingIt() { sample(); installer(null, null, { h, _, p, k -> KeyInstaller.Installed("${h.title}, ${k.label}, $p", true) }) {
        shows("Using the host's key"); type("Server password", "typed"); click("Use this key for the host from now on"); click("Add key"); waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("Cloud PC, laptop, typed").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(cloud, Vault.host(cloud.id)); pressKey(Key.Enter); assertNull(app.installing)
    } }

    /** The key is on the server, but logging in with it doesn't work: the host must keep the login that does. */
    @Test fun installKeyNotVerified() { sample(); installer(pi, work, { _, _, _, _ -> KeyInstaller.Installed("Key added. Could not verify key login.", false) }) {
        click("Add key"); waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("The host keeps the login it has now.", true).fetchSemanticsNodes().isNotEmpty() }; shot("install-unverified")
        assertEquals(pi, Vault.host(pi.id)); click("Done"); assertNull(app.installing)
    } }

    @Test fun installKeyFails() { val g = KeyGen.ed25519("k"); val k = SshKey(label = "k", type = "ED25519", publicKey = g.publicKey); val h = Host(label = "Local", hostname = "127.0.0.1", port = ServerSocket(0).use { it.localPort }, username = "u")
        Secrets.set(k.secretAccount, g.privatePem); Vault.update { it.copy(hosts = listOf(h), keys = listOf(k)) }
        installer(h, null, KeyInstaller::install) {
            click("Add key"); waitUntil(timeoutMillis = 20_000) { onAllNodesWithText("Enter the server password.").fetchSemanticsNodes().isNotEmpty() || onAllNodesWithText("refused", true).fetchSemanticsNodes().isNotEmpty() }
            type("Server password", "pw"); click("Add key"); waitUntil(timeoutMillis = 20_000) { onAllNodesWithText("Adding key…").fetchSemanticsNodes().isEmpty() }
            shot("install-refused"); shows("refused"); assertEquals(h, Vault.host(h.id)); click("Cancel"); assertNull(app.installing)
        }
    }

    @Test fun installKeyNeedsAKey() { Vault.upsertHost(pi); app.page = Page.HOSTS; installer(pi, null, { _, _, _, _ -> error("not called") }) {
        shows("Make one in Keychain first"); shot("install-no-key"); click("Open Keychain"); assertEquals(Page.KEYS, app.page); assertNull(app.installing)
    } }
}
