package com.picad.netssh

import androidx.compose.ui.test.*
import com.google.android.apps.common.testing.accessibility.framework.AccessibilityCheckResult.AccessibilityCheckResultType
import com.google.android.apps.common.testing.accessibility.framework.integrations.espresso.AccessibilityValidator
import androidx.compose.ui.test.junit4.accessibility.enableAccessibilityChecks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreensTest : Base() {
    private val cut = linkedSetOf<String>(); private val access = linkedSetOf<String>()

    /** Opens every screen, dialog and menu, and calls [look] on each. */
    private fun walk(look: (String) -> Unit) {
        fun dialog(name: String, close: String = "Cancel") { look(name); ready(); tap(close) }
        look("Hosts")
        rule.onAllNodesWithContentDescription("More").onFirst().performClick(); look("Host menu"); tap("Edit"); look("Edit host"); tap("Save")
        tap("Production"); look("Group"); back()
        tap("Add"); look("Add menu"); tap("New host"); look("New host"); tap("Save"); look("New host, invalid"); tap("OK"); tap("Back")
        rule.onNode(hasSetTextAction()).performTextReplacement("nothing like this"); look("Search without a result"); tap("Clear")
        tap("Keychain"); look("Keychain"); tap("work-laptop", true); dialog("Public key", "Copy public key")
        tap("Add key"); look("Add key menu"); tap("Paste private key"); type("Private key (PEM / OpenSSH)", "not a key"); tap("Save"); dialog("Paste key, invalid")
        tap("Add key"); tap("Generate Ed25519 key"); dialog("New key")
        rule.onAllNodesWithContentDescription("Add to server").onFirst().performClick(); dialog("Add key to server")
        tap("work-laptop", true); tap("Delete"); dialog("Delete key")
        tap("Port Forwarding"); look("Port Forwarding"); tap("Add rule"); type("Local port", "80"); tap("Save"); assertTrue(shown("between 1024 and 65535")); look("New port forward, invalid")
        tap("Remote"); look("New port forward, Remote"); tap("Dynamic"); look("New port forward, Dynamic"); tap("Back"); tap("Database", true); look("Edit port forward"); tap("Back")
        tap("Snippets"); look("Snippets"); tap("Add snippet"); dialog("New snippet"); tap("Disk usage", true); dialog("Edit snippet", "Save")
        tap("Known Hosts"); look("Known Hosts"); rule.onAllNodesWithContentDescription("Remove").onFirst().performClick(); dialog("Remove known host")
        tap("Connections"); type("user@address", "not an address"); tap("Connect"); assertTrue(shown("Enter an address")); look("Connections"); rule.onNode(hasSetTextAction()).performTextReplacement("")
        tap("Settings"); look("Settings")
        rule.onNodeWithText("Version").performScrollTo(); look("Settings, end")
        tap("Known Hosts"); look("Settings, Known Hosts"); tap("Back"); tap("Port Forwarding"); look("Settings, Port Forwarding"); tap("Back")
        tap("Sync is off"); look("Sync"); tap("Back")
        // The terminal, with a host that doesn't answer.
        ins.runOnMainSync { Vault.update { v -> v.copy(hosts = v.hosts.map { if (it.label == "Raspberry Pi") it.copy(hostname = "127.0.0.1", port = 1) else it }) } }
        for ((name, q) in listOf("Password question" to PasswordQuestion("admin", "203.0.113.10", false, false), "Password question, refused" to PasswordQuestion("administrator", "a-very-long-host-name.internal.example.com:2222", true, true))) {
            ins.runOnMainSync { Sessions.passwordPrompt.value = PasswordPrompt(q, java.util.concurrent.CompletableFuture()) }; dialog(name) }
        ins.runOnMainSync { Sessions.hostKeyPrompt.value = HostKeyPrompt("203.0.113.10", "ssh-ed25519", "SHA256:uNiVztksCsDhcc0u9e8BrDJjVLnvBgF2HkOpGRkWQxw", java.util.concurrent.CompletableFuture()) }; dialog("First connection")
        tap("Vaults"); tap("Hosts")
        rule.onAllNodesWithContentDescription("More").onFirst().performClick(); tap("Install AI tools"); waitFor("the server check") { shown("refused") }; look("AI tools, no connection"); tap("Back")
        tap("Raspberry Pi", true); waitFor("the error in the terminal") { shown("Couldn't connect") }; look("Terminal")
        tap("Add"); look("Terminal menu"); tap("Snippets"); look("Snippets in the terminal"); tap("Restart a service", true); dialog("Snippet values"); back()
        tap("Sessions"); look("Sessions menu"); back(); tap("Close session"); tap("Vaults")
    }
    private fun screenText() = Sessions.active.value?.term?.emulator?.screen?.transcriptText.orEmpty()

    private fun pictures(style: String, scale: Float) {
        for (mode in listOf("Light", "Dark")) {
            shell("settings put system font_scale $scale"); ins.runOnMainSync { Sample.fill(style, mode) }; open()
            val name = "${styleLabel(style)} $mode ${if (scale > 1) "large" else "normal"}"; var n = 0
            walk { s -> picture("$name ${"%02d".format(++n)} $s"); cutText().forEach { cut += "$name, $s: $it" } }
        }
        report("cut-text", cut)
    }
    @Test fun solid() = pictures("iOS 27", 1f)
    @Test fun solidLargeText() = pictures("iOS 27", 2f)
    @Test fun glass() = pictures("Liquid Glass", 1f)
    @Test fun glassLargeText() = pictures("Liquid Glass", 2f)

    /** Google's accessibility checks: names for buttons, size of what can be tapped, contrast. */
    @Test fun accessibility() {
        rule.enableAccessibilityChecks(AccessibilityValidator().setRunChecksFromRootView(true).setThrowExceptionFor(null)
            .addCheckListener { _, results -> results.filter { it.type == AccessibilityCheckResultType.ERROR || it.type == AccessibilityCheckResultType.WARNING }.forEach { r -> now += "${r.type} ${r.sourceCheckClass.simpleName}: ${r.getMessage(java.util.Locale.ENGLISH)} ${r.element?.className} ${r.element?.boundsInScreen}" } })
        for (mode in listOf("Light", "Dark")) { ins.runOnMainSync { Sample.fill(mode = mode) }; open()
            walk { s -> now.clear(); val roots = rule.onAllNodes(isRoot()); for (i in roots.fetchSemanticsNodes().indices) runCatching { roots[i].tryPerformAccessibilityChecks() }; now.forEach { access += "$mode, $s: $it" } } }
        report("accessibility", access)
    }
    private val now = linkedSetOf<String>()

    /** What Settings shows is saved, and is still there after a restart of the screen. */
    @Test fun settingsAreKept() {
        ins.runOnMainSync { Sample.fill() }; open(); tap("Settings")
        tap("Glass"); tap("Light"); tap("Dracula"); tap("Backspace sends Ctrl+H"); tap("Keep screen on during sessions"); tap("Block screenshots"); tap("Block screenshots")
        rule.onNode(SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.ProgressBarRangeInfo)).performScrollTo().performTouchInput { swipe(center, centerRight) }
        rule.waitForIdle(); val s = Vault.s.settings
        assertEquals(Settings(theme = "Dracula", fontSize = s.fontSize, backspaceCtrlH = true, keepScreenOn = false, uiStyle = "Liquid Glass", appearance = "Light"), s); assertTrue("the slider moves, now ${s.fontSize}", s.fontSize > 16)
        ins.runOnMainSync { Vault.init(app) }; assertEquals(s, Vault.s.settings)
    }

    /** New host, key, snippet, rule: typed in, saved, changed and deleted. */
    @Test fun addChangeDelete() {
        open(); tap("Add"); tap("New host"); type("Label", "One"); type("Hostname or IP", "one.example.com"); type("Port", "99999"); tap("Save"); assertTrue(shown("between 1 and 65535")); tap("OK")
        type("Port", "2200"); type("Username", "me"); type("Password", "secret"); type("Group", "Lab"); tap("Save")
        val h = Vault.s.hosts.single(); assertEquals(listOf("One", "one.example.com", 2200, "me", "Lab"), listOf(h.label, h.hostname, h.port, h.username, h.group)); assertEquals("secret", Secrets.get(h.passwordAccount))
        tap("Lab"); tap("More"); tap("Duplicate"); assertEquals(2, Vault.s.hosts.size); assertEquals("secret", Secrets.get(Vault.s.hosts[1].passwordAccount))
        rule.onAllNodesWithContentDescription("More").onFirst().performClick(); tap("Delete"); ready(); tap("Delete"); assertEquals(1, Vault.s.hosts.size); back(); waitFor("the way back out of the group") { shown("Keychain") }
        tap("Keychain"); tap("Add key"); tap("Generate Ed25519 key"); type("Label", "mine"); tap("OK"); assertTrue(shown("ssh-ed25519 AAAA")); tap("Copy public key"); assertEquals("mine", Vault.s.keys.single().label)
        tap("Snippets"); tap("Add snippet"); type("Name", "List"); type("Command", "ls -l"); tap("Save"); assertEquals("ls -l", Vault.s.snippets.single().script)
        tap("Port Forwarding"); tap("Add rule"); type("Label", "web"); type("Local port", "8088"); tap("Save"); assertEquals(8088, Vault.s.forwards.single().localPort)
        tap("web", true); tap("Remote"); type("Port on the server", "90"); tap("Save"); Vault.s.forwards.single().let { assertEquals(listOf("remote", 90, "127.0.0.1", 80), listOf(it.kind, it.localPort, it.remoteHost, it.remotePort)) }
        tap("Delete"); ready(); answer("Delete"); assertTrue(Vault.s.forwards.isEmpty())
    }
}
