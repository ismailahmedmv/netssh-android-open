package com.picad.netssh.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import com.picad.netssh.*
import kotlinx.coroutines.job
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.session.ServerSession
import org.apache.sshd.server.shell.ShellFactory
import org.apache.sshd.sftp.server.FileHandle
import org.apache.sshd.sftp.server.SftpEventListener
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files.createSymbolicLink
import java.nio.file.Files.createTempDirectory
import java.nio.file.Path
import java.security.KeyPairGenerator
import javax.swing.SwingUtilities
import kotlin.test.*

/** A real SSH server with SFTP on this computer. [slow]: writing and reading 32 KB takes a moment, so 20 MB takes some seconds. */
private class SftpServer : AutoCloseable {
    val home: File = createTempDirectory("sftp-home").toFile()
    @Volatile var slow = false; @Volatile var ended = false
    private val pause = object : SftpEventListener {
        private fun hold() { if (slow) Thread.sleep(10) }
        override fun destroying(s: ServerSession) { ended = true }
        override fun writing(s: ServerSession, id: String, h: FileHandle, offset: Long, data: ByteArray, dataOffset: Int, dataLen: Int) = hold()
        override fun reading(s: ServerSession, id: String, h: FileHandle, offset: Long, data: ByteArray, dataOffset: Int, dataLen: Int) = hold()
    }
    val server: SshServer = SshServer.setUpDefaultServer().apply {
        host = "127.0.0.1"; port = 0; keyPairProvider = KeyPairProvider.wrap(hostKey); passwordAuthenticator = PasswordAuthenticator { _, p, _ -> p == "pw" }
        shellFactory = ShellFactory { Quiet() }; subsystemFactories = listOf(SftpSubsystemFactory().apply { addSftpEventListener(pause) }); fileSystemFactory = VirtualFileSystemFactory(home.toPath()); start()
    }
    override fun close() { slow = false; server.stop(true); home.setWritable(true); home.deleteRecursively() }
    /** A shell that says nothing. */
    private class Quiet : Command {
        override fun setInputStream(i: InputStream) {}
        override fun setOutputStream(o: OutputStream) {}
        override fun setErrorStream(e: OutputStream) {}
        override fun setExitCallback(c: ExitCallback) {}
        override fun start(c: ChannelSession, env: Environment) {}
        override fun destroy(c: ChannelSession) {}
    }
    companion object { val hostKey by lazy { KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()!! } }
}

@OptIn(ExperimentalTestApi::class)
class FilesTest : PageTest() {
    private val sv = SftpServer(); private val home = sv.home; private val pc = createTempDirectory("pc").toFile()
    private lateinit var session: SshSession; private lateinit var f: Files
    private val old = "o".repeat(300_000); private val new = "n".repeat(3_000_000)

    @BeforeTest fun connect() {
        HostKeys.asker = HostKeyAsker { true }
        val h = Host(label = "Cloud PC", hostname = "127.0.0.1", port = sv.server.port, username = "u"); Secrets.set(h.passwordAccount, "pw"); Vault.upsertHost(h)
        session = SshSession(h); session.start(80, 24); until("connected") { session.status.value == SessionStatus.CONNECTED }
        f = ui { Files(session) }
    }
    @AfterTest fun disconnect() { ui { f.close() }; session.close(); sv.close(); pc.deleteRecursively(); HostKeys.asker = HostKeyAsker { false } }

    private fun <T> ui(g: () -> T): T { var r: Result<T>? = null; SwingUtilities.invokeAndWait { r = runCatching(g) }; return r!!.getOrThrow() }
    private fun until(what: String, ok: () -> Boolean) { val end = System.nanoTime() + 15_000_000_000; while (!ui(ok)) { if (System.nanoTime() > end) fail("Timed out: $what"); Thread.sleep(5) } }
    /** Everything the model started has ended. */
    private fun idle() = until("idle") { f.scope.coroutineContext.job.children.none() }
    private fun go(dir: String?) { ui { f.open(dir) }; idle() }
    private fun names() = f.items.map { it.name }
    private fun local(name: String, text: String = new) = File(pc, name).apply { writeText(text) }
    private fun item(name: String) = f.items.first { it.name == name }
    private fun results() = f.results.map { it.text }
    private fun big(name: String) = local(name, "n".repeat(20_000_000))
    private fun halfWay() = until("half way") { f.transfers.firstOrNull()?.let { it.done > 0 } == true }

    @Test fun folders() {
        File(home, "www").mkdir(); File(home, "www/index.html").writeText("hi"); File(home, "B.txt").writeText("b"); File(home, "a.txt").writeText("a")
        go(null); assertEquals("/", f.path); assertEquals(listOf("www", "a.txt", "B.txt"), names())
        go("/www"); assertEquals("/www", f.path); assertEquals(listOf("index.html"), names())
        ui { f.up() }; idle(); assertEquals("/", f.path)
        // One that can't be opened: say so and stay.
        go("/nope"); assertEquals("/", f.path); assertEquals("Could not open /nope: it does not exist.", f.problem); assertEquals(3, f.items.size); assertFalse(f.loading)
        ui { f.refresh() }; idle(); assertNull(f.problem)
    }

    @Test fun aSlowAnswerComesTooLate() {
        File(home, "slow").mkdir(); File(home, "fast").mkdir(); File(home, "fast/x").writeText("x")
        repeat(400) { createSymbolicLink(File(home, "slow/$it").toPath(), Path.of("nowhere")) }   // each link is one more question to the server
        go(null); ui { f.open("/slow"); f.open("/fast") }
        until("fast") { f.path == "/fast" }; assertTrue(f.scope.coroutineContext.job.children.any(), "the slow one was too fast"); idle()
        assertEquals("/fast", f.path); assertEquals(listOf("x"), names())
        // The same when the list of the slow folder is only brought up to date after a change there.
        go("/slow"); ui { f.newFolder("sub") {} }; until("made") { File(home, "slow/sub").exists() }; ui { f.open("/fast") }; idle()
        assertEquals("/fast", f.path); assertEquals(listOf("x"), names())
    }

    @Test fun changes() {
        File(home, "a").writeText("a"); File(home, "b").writeText("b"); go(null); var said: String? = "?"
        fun op(g: ((String?) -> Unit) -> Unit): String? { said = "?"; ui { g { said = it } }; idle(); return said }
        assertNull(op { f.newFolder("dir", it) }); assertEquals(listOf("dir", "a", "b"), names())
        assertEquals("\"dir\" already exists in this folder.", op { f.newFolder("dir", it) }); assertEquals("\"x/y\" is not a valid name.", op { f.newFolder("x/y", it) })
        assertNull(op { f.rename(item("a"), "c", it) }); assertEquals(listOf("dir", "b", "c"), names())
        assertEquals("\"b\" already exists in this folder.", op { f.rename(item("c"), "b", it) }); assertEquals("b", File(home, "b").readText())
        File(home, "dir/x").writeText("x"); ui { f.delete(item("dir")) }; idle(); assertTrue("only empty folders" in f.problem!!, f.problem); assertTrue(File(home, "dir/x").exists())
        ui { f.delete(item("b")) }; idle(); assertNull(f.problem); assertEquals(listOf("dir", "c"), names())
    }

    @Test fun uploadNew() {
        go(null); val a = local("a.txt"); val b = local("b.txt", ""); ui { f.upload(listOf(a, b)) }; idle()
        assertNull(f.question); assertEquals(new, File(home, "a.txt").readText()); assertEquals("", File(home, "b.txt").readText()); assertEquals(listOf("a.txt", "b.txt"), names()); assertEquals(listOf("Uploaded b.txt."), results())
        // A folder in the way is an error, and doesn't hold up the others.
        File(home, "c").mkdir(); ui { f.upload(listOf(local("c", "c"), local("d", "d"))) }; idle()
        assertNull(f.question); assertEquals(listOf("Could not upload c: the server has a folder with this name.", "Uploaded d."), results()); assertTrue(File(home, "c").isDirectory)
    }

    @Test fun uploadOver() {
        File(home, "a").writeText(old); File(home, "b").writeText(old); go(null); val three = listOf(local("a"), local("b"), local("c"))
        ui { f.upload(three) }; idle(); val q = f.question!!; assertEquals(listOf("a", "b"), q.old.map { it.name }); assertEquals(listOf("c"), q.new.map { it.name }); assertTrue(f.transfers.isEmpty() && !File(home, "c").exists())
        ui { f.answer(false) }; idle(); assertNull(f.question); assertEquals(old, File(home, "a").readText()); assertEquals(new, File(home, "c").readText())
        ui { f.upload(three.take(2)) }; idle(); ui { f.answer(true) }; idle(); assertEquals(new, File(home, "a").readText()); assertEquals(new, File(home, "b").readText()); assertFalse(f.results.any { it.bad })
    }

    @Test fun appearedWhileWaiting() {
        go(null); sv.slow = true; ui { f.upload(listOf(big("a"), local("b"))) }; halfWay()
        File(home, "b").writeText(old); sv.slow = false; idle()
        assertEquals(old, File(home, "b").readText()); assertTrue("Upload it again to replace it." in results().last(), results().toString())
    }

    @Test fun stopping() {
        File(home, "a").writeText(old); go(null); sv.slow = true; assertNull(f.closingWarning)
        ui { f.upload(listOf(big("a"))) }; idle(); ui { f.answer(true) }; halfWay()
        assertEquals("a is being replaced on the server. Closing now leaves the file there cut short.", f.closingWarning)
        ui { f.upload(listOf(local("n1"), local("n2"))) }; until("waiting") { f.transfers.size == 3 }; assertTrue(f.closingWarning!!.endsWith(" 2 more files are waiting."))
        ui { f.cancel(f.transfers[2]) }; assertEquals(2, f.transfers.size); ui { f.dropWaiting() }; assertEquals(1, f.transfers.size)
        ui { f.cancel(f.transfers[0]) }; sv.slow = false; idle()
        assertEquals(listOf("Upload of a stopped. The file on the server may be cut short. Upload it again."), results()); assertTrue(File(home, "a").length() < 20_000_000); assertNull(f.closingWarning)
        // A new file is removed again, so there is nothing to warn about.
        sv.slow = true; ui { f.upload(listOf(big("n"))) }; halfWay(); assertTrue("cut short" in f.closingWarning!!); ui { f.cancel(f.transfers[0]) }; sv.slow = false; idle()
        assertEquals("Upload of n cancelled.", results().last()); assertFalse(File(home, "n").exists()); assertFalse("n" in names())
    }

    @Test fun failures() {
        // The old file wasn't touched: it can't be opened here.
        File(home, "a").writeText(old); go(null); val a = local("a"); ui { f.upload(listOf(a)) }; idle(); a.delete(); ui { f.answer(true) }; idle()
        assertEquals(listOf("a is not a file. Only files can be uploaded."), results()); assertEquals(old, File(home, "a").readText()); ui { f.results.clear() }
        // The connection breaks half way.
        sv.slow = true; ui { f.upload(listOf(big("a"))) }; idle(); ui { f.answer(true); f.upload(listOf(local("b"), local("c"))) }; halfWay(); until("waiting") { f.transfers.size == 3 }
        sv.server.stop(true); sv.slow = false; idle()
        assertTrue(results()[0].startsWith("Could not upload a: "), results().toString()); assertTrue(results()[0].endsWith("The file on the server may be cut short. Upload it again.")); assertTrue(f.transfers.isEmpty()); assertTrue(f.results.all { it.bad })
        until("lost") { session.status.value == SessionStatus.DISCONNECTED }; ui { f.refresh() }; idle(); assertNotNull(f.problem); assertFalse(f.loading)
    }

    @Test fun download() {
        big("a").copyTo(File(home, "a")); go(null); val to = local("save.txt", "before")
        sv.slow = true; ui { f.download(item("a"), to) }; halfWay(); assertEquals("a is still being downloaded. Closing stops that.", f.closingWarning)
        ui { f.cancel(f.transfers[0]) }; sv.slow = false; idle(); assertEquals("before", to.readText()); assertEquals(listOf("Download of a cancelled."), results())
        ui { f.download(item("a"), to) }; idle(); assertEquals(20_000_000, to.length()); assertEquals(listOf("Downloaded a."), results())
        File(home, "a").delete(); ui { f.download(item("a"), to) }; idle(); assertEquals(listOf("Could not download a: it does not exist."), results()); assertEquals(20_000_000, to.length())
    }

    @Test fun closing() {
        go(null); sv.slow = true; ui { f.upload(listOf(big("a"))) }; halfWay(); ui { f.close() }; sv.slow = false
        until("SFTP closed") { sv.ended }; assertEquals(SessionStatus.CONNECTED, session.status.value)
    }

    @Test fun sizesAndNames() {
        assertEquals(listOf("5 B", "1.5 KB", "2.0 MB", "3.0 GB"), listOf(5L, 1536L, 2L shl 20, 3L shl 30).map { humanSize(it).replace(',', '.') })
        assertEquals("a??b?c d é 日本", shown("a\n\u001bb\u202Ec d é 日本")); assertEquals(56, short("x".repeat(300)).length)
    }

    // ---- The panel

    private val status = mutableStateOf(SessionStatus.CONNECTED); private var chosen = listOf<File>(); private var target: File? = null; private var proposed = ""
    private fun panel(test: DesktopComposeUiTest.() -> Unit) = page({
        val st by status
        Box(Modifier.fillMaxSize(), Alignment.TopEnd) { Column(Modifier.width(279.dp).height(690.dp).background(Ui.Dark.panel).padding(16.dp), Arrangement.spacedBy(10.dp)) {
            FilesView(f, st, if (st == SessionStatus.DISCONNECTED) "The connection was lost." else null, { chosen }, { proposed = it; target })
        } }
    }, test)
    private fun DesktopComposeUiTest.sees(text: String, part: Boolean = false) = waitUntil("\"$text\"", 10_000) { onAllNodesWithText(text, part).fetchSemanticsNodes().isNotEmpty() }
    private fun DesktopComposeUiTest.soon(ok: () -> Boolean) = waitUntil(timeoutMillis = 10_000, condition = ok)
    private fun DesktopComposeUiTest.press(label: String) { onNodeWithContentDescription(label).performClick(); waitForIdle() }
    private fun DesktopComposeUiTest.dialog(button: String) { onAllNodes(hasText(button) and hasClickAction()).onLast().performClick(); waitForIdle() }

    @Test fun browsing() {
        val deep = "a-rather-long-folder-name/with-another-long-one/and-the-end"; File(home, deep).mkdirs(); File(home, "notes\u202Etxt.exe" + if (AppDirs.isWindows) "x" else "\nx").writeText(old); File(home, "x".repeat(200)).writeText("x"); File(home, "movie.mp4").writeText(new)
        listOf("projects", "public_html", ".ssh").forEach { File(home, it).mkdir() }; repeat(30) { File(home, "log-$it.txt").writeText("x".repeat(it * 700)) }
        panel {
            ui { f.open(null) }; sees("projects"); idle(); shot("sftp-list"); onNodeWithContentDescription("Up one folder").assertIsNotEnabled()
            // Double-clicking a folder opens only that one.
            onNodeWithText("a-rather-long-folder-name").performMouseInput { doubleClick() }; sees("with-another-long-one"); idle(); assertEquals("/a-rather-long-folder-name", f.path)
            Thread.sleep(450); onNodeWithText("with-another-long-one").performClick(); sees("and-the-end"); idle(); Thread.sleep(450)
            onNodeWithText("and-the-end").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.RequestFocus); onNodeWithText("and-the-end").performKeyInput { pressKey(Key.Enter) }
            sees("This folder is empty."); shot("sftp-deep"); assertEquals("/$deep", f.path); 
            // A long path keeps its end. How much of it fits depends on the system's font.
            val shown = onNodeWithContentDescription("/$deep").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text].single().text
            assertTrue(shown.startsWith("…") && "/$deep".endsWith(shown.drop(1)) && shown.length > 20, shown); press("Up one folder"); sees("and-the-end")
        }
    }

    @Test fun downloading() {
        File(home, "con.t\u202Ext").writeText("hello"); val to = File(pc, "saved")
        panel {
            ui { f.open(null) }; sees("con.t?xt"); onNodeWithText("con.t?xt").performClick(); waitForIdle(); assertEquals("", proposed)
            onNodeWithText("con.t?xt").performMouseInput { doubleClick() }; soon { proposed != "" }; idle(); assertEquals("_con.t_xt", proposed); assertTrue(f.results.isEmpty())   // no file was chosen
            target = to; onNodeWithText("con.t?xt").performMouseInput { rightClick() }; sees("Download"); shot("sftp-menu"); onNodeWithText("Download").performClick(); sees("Downloaded con.t?xt."); assertEquals("hello", to.readText())
            to.delete(); onNodeWithText("con.t?xt").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.RequestFocus); onNodeWithText("con.t?xt").performKeyInput { pressKey(Key.Enter) }; soon { to.exists() }; idle()
            press("Dismiss"); assertTrue(f.results.isEmpty())
        }
    }

    @Test fun naming() {
        File(home, "a.txt").writeText("a"); File(home, "b.txt").writeText("b")
        panel {
            ui { f.open(null) }; sees("a.txt"); press("New folder"); onNodeWithContentDescription("Name").assertIsFocused().performKeyInput { pressKey(Key.Enter) }; sees("Enter a name.")
            onNodeWithContentDescription("Name").performTextInput(" a.txt "); dialog("Create"); sees("\"a.txt\" already exists in this folder."); shot("sftp-new-folder")
            onNodeWithContentDescription("Name").performTextReplacement("docs"); onNodeWithContentDescription("Name").performKeyInput { pressKey(Key.Enter) }; sees("docs"); soon { app.overlays.value == 0 }; assertTrue(File(home, "docs").isDirectory)
            onNodeWithContentDescription("More for a.txt").apply { performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.RequestFocus); performKeyInput { pressKey(Key.Enter) } }; sees("Rename"); shot("sftp-more"); onNodeWithText("Rename").performClick(); onNodeWithContentDescription("Name").performTextReplacement("z.txt"); dialog("Rename"); soon { app.overlays.value == 0 }; idle(); sees("z.txt"); assertTrue(File(home, "z.txt").exists())
            press("More for b.txt"); onNodeWithText("Delete").performClick(); waitForIdle(); sees("Delete b.txt?"); shot("sftp-delete"); dialog("Cancel"); idle(); assertTrue(File(home, "b.txt").exists())
            press("More for b.txt"); onNodeWithText("Delete").performClick(); dialog("Delete"); soon { !File(home, "b.txt").exists() }; soon { onAllNodesWithText("b.txt").fetchSemanticsNodes().isEmpty() }
        }
    }

    @Test fun replacing() {
        File(home, "site.zip").writeText(old); File(home, "logo.png").writeText(old); chosen = listOf(local("site.zip"), local("logo.png"), local("readme.md"))
        panel {
            ui { f.open(null) }; sees("site.zip"); press("Upload files"); sees("Replace 2 files?"); shot("sftp-replace-many"); dialog("Don't replace"); sees("Uploaded readme.md."); assertEquals(old, File(home, "site.zip").readText())
            sv.slow = true; chosen = listOf(big("site.zip")); press("Upload files"); sees("Replace site.zip?"); shot("sftp-replace"); dialog("Replace")
            until("15%") { f.transfers[0].percent >= 15 }; waitForIdle(); shot("sftp-progress")
            chosen = listOf(local("more.txt"), local("last.txt")); press("Upload files"); sees("2 more waiting"); shot("sftp-waiting"); press("Refresh")
            onNodeWithText("Cancel").performClick(); sees("Stop replacing site.zip?"); shot("sftp-stop"); dialog("Keep uploading"); assertFalse(f.transfers[0].stop.value); onNodeWithText("Remove").performClick(); waitForIdle(); assertEquals(1, f.transfers.size)
            onNodeWithText("Cancel").performClick(); dialog("Stop upload"); assertTrue(f.transfers[0].stop.value); sees("Stopping…"); sv.slow = false; sees("may be cut short", true); idle(); waitForIdle(); shot("sftp-stopped")
            // The question goes away when the upload is finished first.
            sv.slow = true; chosen = listOf(big("logo.png")); press("Upload files"); sees("Replace logo.png?"); dialog("Replace"); halfWay(); onNodeWithText("Cancel").performClick(); sees("Stop replacing logo.png?")
            sv.slow = false; sees("Uploaded logo.png."); soon { app.overlays.value == 0 }; assertEquals(20_000_000, File(home, "logo.png").length())
        }
    }

    @Test fun lost() {
        File(home, "a").writeText(old)
        panel {
            ui { f.open(null) }; sees("a"); sv.slow = true; chosen = listOf(big("a")); press("Upload files"); sees("Replace a?"); dialog("Replace"); halfWay()
            sv.server.stop(true); sv.slow = false; idle(); status.value = SessionStatus.DISCONNECTED; sees("The connection was lost."); onNodeWithText("may be cut short", true).assertExists(); shot("sftp-lost")
        }
    }
}
