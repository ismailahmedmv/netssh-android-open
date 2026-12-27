@file:OptIn(ExperimentalTestApi::class)
package com.picad.netssh.desktop

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import com.picad.netssh.*
import kotlin.random.Random
import kotlin.test.*

/** Every page and dialog in the smallest window and in a big one, with long names, and random clicks. Pictures go to NETSSH_SHOTS. */
class ScreensTest : PageTest() {
    private val long = "Database for the accounting department in the northern islands"

    private fun fill() {
        val keys = listOf("laptop", "old workstation in the server room behind the kitchen").map { n -> val g = KeyGen.ed25519(n); SshKey(label = n, type = "ED25519", publicKey = g.publicKey).also { Secrets.set(it.secretAccount, g.privatePem) } }
        val hosts = listOf(Host(label = "Web Server", hostname = "web.example.com", username = "admin", group = "Production", keyId = keys[0].id, lastConnected = 1),
            Host(label = long, hostname = "db-primary.accounting.internal.example.com", port = 2222, username = "postgres-administrator", group = "Customers in the northern islands", keyId = keys[1].id),
            Host(hostname = "192.0.2.44", username = "pi")) + (1..12).map { Host(label = "Node $it", hostname = "10.0.0.$it", username = "ci", group = "Rack ${it % 5}") }
        Vault.update { it.copy(hosts = hosts, keys = keys, identities = listOf(Identity("i1", "Deploy", "deploy", keys[0].id)),
            snippets = listOf(Snippet(name = "Disk usage", script = "df -h"), Snippet(name = "Restart a service on every machine and show the last lines of its log", script = "sudo systemctl restart {{SERVICE}} && journalctl -u {{SERVICE}} -n 50 --no-pager --output=short-iso")),
            forwards = listOf(PortForward(label = "Database of the accounting department", hostId = hosts[1].id, localPort = 15432, remoteHost = "db-replica.accounting.internal.example.com", remotePort = 5432), PortForward(label = "", hostId = hosts[0].id, localPort = 8080, remoteHost = "127.0.0.1", remotePort = 80, enabled = false)),
            knownHosts = it.knownHosts + (hosts.take(3).map { h -> KnownHost("${h.hostname}:${h.port}", "ssh-ed25519", "SHA256:abcdefghijklmnopqrstuvwxyz0123456789ABCDEFG") })) }
    }

    private fun window(width: Int, height: Int, test: DesktopComposeUiTest.() -> Unit) = runDesktopComposeUiTest(width, height) {
        setContent { CompositionLocalProvider(LocalOverlays provides app.overlays) { VaultScreen(app); Dialogs(app) {} } }
        waitForIdle(); test()
    }

    @Test fun smallestWindow() = everything("small", 940, 556)
    @Test fun bigWindow() = everything("big", 1920, 1036)

    private fun everything(size: String, w: Int, h: Int) {
        fill();
        window(w, h) {
            for (p in Page.entries) { app.show(p); waitForIdle(); shot("$size-${p.name.lowercase()}") }
            val host = Vault.s.hosts[1]
            app.show(Page.HOSTS); app.editing = host; waitForIdle(); shot("$size-edit-host")
            for (b in listOf("Save", "Cancel")) assertTrue(onAllNodes(hasText(b) and hasClickAction()).fetchSemanticsNodes().any { it.boundsInRoot.bottom <= h && it.boundsInRoot.height > 10 }, "$b is outside the window")
            app.editing = null; app.installing = host to Vault.s.keys[1]; waitForIdle(); shot("$size-add-key"); app.installing = null
            app.problem = "Couldn't save the change. There is not enough space on the disk."; waitForIdle(); shot("$size-problem"); app.problem = null
            app.questions += KeyQuestion(HostKeyQuestion("db-primary.accounting.internal.example.com:2222", "ssh-ed25519", "SHA256:abcdefghijklmnopqrstuvwxyz0123456789ABCDEFG", false)); waitForIdle(); shot("$size-host-key")
            app.questions.clear(); waitForIdle()
        }
    }

    /** No button without a name: Narrator reads it. */
    @Test fun everyButtonHasAName() { fill(); window(1280, 756) {
        val bad = sortedSetOf<String>()
        for (p in Page.entries) { app.show(p); waitForIdle()
            onAllNodes(hasClickAction()).fetchSemanticsNodes().filter { it.config.getOrNull(SemanticsProperties.ContentDescription).isNullOrEmpty() && it.config.getOrNull(SemanticsProperties.Text).isNullOrEmpty() && it.config.getOrNull(SemanticsProperties.EditableText) == null }
                .forEach { bad += "${p.title} ${it.boundsInRoot}" } }
        assertEquals(sortedSetOf(), bad)
    } }

    @Test fun randomClicks() { for (seed in listOf(11, 22, 33)) { Vault.update { it.copy(hosts = emptyList(), keys = emptyList()) }; fill(); val r = Random(seed); val steps = ArrayDeque<String>()
        try { window(1100, 700) { repeat(700) {
            // Not the sync page: its button opens Google's sign-in in the browser.
            if (app.page == Page.SYNC) app.show(Page.HOSTS)
            val roots = onAllNodes(isRoot()); val top = roots.fetchSemanticsNodes().lastIndex; val at = Offset(r.nextInt(1, 1099).toFloat(), r.nextInt(1, 699).toFloat())
            when (r.nextInt(12)) {
                in 0..4 -> { steps += "click $at"; roots[top].performMouseInput { click(at) } }
                5 -> { steps += "right click $at"; roots[top].performMouseInput { rightClick(at) } }
                in 6..9 -> { val all = onAllNodes(hasClickAction() and !hasText("Privacy policy") and !hasText("Support") and !hasText("Sync")); val n = all.fetchSemanticsNodes().size
                    if (n > 0) { val i = r.nextInt(n); steps += "button $i of $n"; runCatching { all[i].performClick() }.onFailure { if (it !is AssertionError && it !is IllegalStateException) throw it } } }
                10 -> { steps += "type"; val f = onAllNodes(hasSetTextAction()); if (f.fetchSemanticsNodes().isNotEmpty()) runCatching { f.onFirst().performTextInput("a{{1") }.onFailure { if (it !is AssertionError && it !is IllegalStateException) throw it } }
                else -> { steps += "escape"; roots[top].performKeyInput { pressKey(androidx.compose.ui.input.key.Key.Escape) } }
            }
            waitForIdle(); while (steps.size > 25) steps.removeFirst()
        } } } catch (e: Throwable) { throw AssertionError("seed $seed after:\n${steps.joinToString("\n")}", e) } } }
}
