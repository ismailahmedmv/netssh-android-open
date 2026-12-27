package com.picad.netssh

// Runs on an emulator with scripts/emulator-tests.sh, never on a phone with a real vault: each test starts by emptying it.
// Only made-up hosts and keys here: pictures and logs of these tests are public.

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import java.io.File

abstract class Base {
    @get:Rule val rule = createEmptyComposeRule()
    val ins = InstrumentationRegistry.getInstrumentation()!!; val app = ins.targetContext.applicationContext!!
    private var scenario: ActivityScenario<MainActivity>? = null

    @Before fun onlyOnAnEmulator() {
        assumeTrue("These tests empty the vault", android.os.Build.HARDWARE in listOf("ranchu", "goldfish"))
        shell("settings put secure show_ime_with_hard_keyboard 0"); empty()
    }
    @After fun close() { ins.runOnMainSync { Sessions.open.toList().forEach(Sessions::close); Sessions.active.value = null }; scenario?.close(); shell("settings put system font_scale 1.0") }

    fun shell(c: String): String = ParcelFileDescriptor.AutoCloseInputStream(ins.uiAutomation.executeShellCommand(c)).use { String(it.readBytes()) }
    fun empty() = ins.runOnMainSync { Sessions.open.toList().forEach(Sessions::close); Sessions.active.value = null; Vault.update { Snapshot() } }
    fun open() { scenario?.close(); scenario = ActivityScenario.launch(MainActivity::class.java); rule.waitForIdle() }

    /** As when the user goes to another app and comes back. */
    fun leaveAndReturn(away: () -> Unit = {}) { scenario!!.moveToState(Lifecycle.State.CREATED); away(); scenario!!.moveToState(Lifecycle.State.RESUMED) }

    /** A thing to tap with this text or description. */
    fun tappable(s: String, part: Boolean = false) = rule.onAllNodes((hasText(s, part) or hasContentDescription(s, part)) and hasClickAction()).onFirst()
    fun tap(s: String, part: Boolean = false) { val n = tappable(s, part); runCatching { n.performScrollTo() }; n.performClick(); rule.waitForIdle() }
    /** A button of the open question, also when the screen behind it has one with the same name. */
    fun answer(s: String) { rule.onNode(hasText(s) and hasClickAction() and hasAnyAncestor(isDialog())).performClick(); rule.waitForIdle() }
    fun type(label: String, s: String) { val n = rule.onAllNodes(hasSetTextAction() and hasText(label)).onFirst(); runCatching { n.performScrollTo() }; n.performTextReplacement(s); rule.waitForIdle() }
    fun shown(s: String) = rule.onAllNodes(hasText(s, true)).fetchSemanticsNodes(false).isNotEmpty()
    fun waitFor(what: String, ms: Long = 20_000, ok: () -> Boolean) = try { rule.waitUntil(ms) { ok() } } catch (e: Throwable) { picture("failed-$what"); throw AssertionError("Timed out waiting for: $what", e) }
    /** Questions take an answer only after a moment, counted by the test's own clock and not by a sleep. */
    fun ready() { rule.mainClock.advanceTimeBy(800); rule.waitForIdle() }
    /** The pause before it: a dialog that is still closing would take the Back. */
    fun back() { rule.waitForIdle(); Thread.sleep(500); ins.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK); Thread.sleep(400); rule.waitForIdle() }

    fun picture(name: String) {
        rule.waitForIdle(); Thread.sleep(350); val b = ins.uiAutomation.takeScreenshot() ?: return
        val dir = File(app.getExternalFilesDir(null), "pictures").apply { mkdirs() }
        File(dir, name.replace(Regex("[^A-Za-z0-9.-]+"), "_") + ".jpg").outputStream().use { Bitmap.createScaledBitmap(b, b.width / 2, b.height / 2, true).compress(Bitmap.CompressFormat.JPEG, 80, it) }
    }

    /** Text on the screen that doesn't fit its place, or was cut with "…". */
    fun cutText(): List<String> = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), true).fetchSemanticsNodes(false).mapNotNull { n ->
        val r = mutableListOf<TextLayoutResult>(); ins.runOnMainSync { n.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(r) }
        val t = r.firstOrNull() ?: return@mapNotNull null
        val cut = t.multiParagraph.height > t.size.height + 2 || (0 until t.lineCount).any(t::isLineEllipsized)
        if (cut && n.config.getOrNull(SemanticsActions.SetText) == null) t.layoutInput.text.text.take(60) else null
    }
    /** For the job's log and its summary. */
    fun report(file: String, lines: Collection<String>) = File(app.getExternalFilesDir(null), "$file.txt").appendText(lines.joinToString("") { "$it\n" })

    object Sample {
        fun fill(style: String = "iOS 27", mode: String = "Dark") {
            val g = KeyGen.ed25519("sample"); val k = SshKey(label = "work-laptop", type = "ED25519", publicKey = g.publicKey)
            Secrets.set(k.secretAccount, g.privatePem)
            val web = Host(label = "Web Server", hostname = "web.example.com", port = 2222, username = "deploy", keyId = k.id, group = "Production")
            val sn = Snippet(name = "Restart a service", script = "sudo systemctl restart {{SERVICE}}")
            Vault.update { Snapshot(
                hosts = listOf(web, Host(label = "Database", hostname = "db.example.com", username = "admin", group = "Production"), Host(label = "Home Router", hostname = "192.0.2.1", username = "admin", group = "Home"),
                    Host(label = "Raspberry Pi", hostname = "192.0.2.7", username = "pi"), Host(label = "A server with quite a long name for a phone", hostname = "a-very-long-host-name.internal.example.com", username = "administrator")),
                keys = listOf(k, SshKey(label = "old-key", type = "RSA", publicKey = "ssh-rsa AAAA")),
                snippets = listOf(Snippet(name = "Disk usage", script = "df -h"), sn, Snippet(name = "Top processes", script = "ps aux --sort=-%cpu | head")),
                knownHosts = listOf(KnownHost("web.example.com:2222", "ssh-ed25519", "SHA256:uNiVztksCsDhcc0u9e8BrDJjVLnvBgF2HkOpGRkWQxw")),
                forwards = listOf(PortForward(label = "Database", hostId = web.id, localPort = 5432, remoteHost = "127.0.0.1", remotePort = 5432)),
                settings = Settings(uiStyle = style, appearance = mode)) }
        }
    }
}
