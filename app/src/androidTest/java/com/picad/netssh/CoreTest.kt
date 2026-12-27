package com.picad.netssh

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.ui.test.*
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.net.Socket

/** The app against the throwaway SSH server that scripts/emulator-tests.sh starts next to the emulator. */
class CoreTest : Base() {
    private val args = InstrumentationRegistry.getArguments()
    private val port = args.getString("sshPort")?.toInt() ?: 0; private val user = args.getString("sshUser").orEmpty(); private val pw = args.getString("sshPassword").orEmpty()
    private val address = args.getString("sshHost") ?: "10.0.2.2"
    private lateinit var host: Host

    @Before fun server() {
        assumeTrue("needs the test server", port > 0)
        host = Host(id = "h", label = "Test", hostname = address, port = port, username = user)
        ins.runOnMainSync { Secrets.set(host.passwordAccount, pw); Vault.update { Snapshot(hosts = listOf(host)) } }
    }
    private val s get() = Sessions.active.value!!
    private fun text() = Sessions.active.value?.term?.emulator?.screen?.transcriptText.orEmpty()
    private fun connect(trust: Boolean = true) {
        open(); tap("Test", true)
        if (trust) trust()
        waitFor("the connection") { s.connected.value }
    }
    private fun trust() { waitFor("the question about the host key") { shown("First time connecting") }; ready(); answer("Trust") }
    private fun password(s: String) { waitFor("the question about the password") { shown("Password for $user@$address") }; type("Password", s); answer("Connect") }
    private fun run(cmd: String, answer: String, ms: Long = 20_000) { ins.runOnMainSync { s.send(cmd + "\n") }; waitFor("answer to $cmd", ms) { text().contains(answer) } }

    @Test fun passwordThenKey() {
        connect(); run("echo \$((6*7))x", "42x"); picture("core connected")
        tap("Close session"); tap("Keychain"); tap("Add key"); tap("Generate Ed25519 key"); type("Label", "test-key"); tap("OK"); tap("Add to a server", true); answer("Add key")
        waitFor("the key is installed", 40_000) { shown("Key login verified") }; picture("core key installed"); tap("Done")
        assertEquals("the host uses the key now", Vault.s.keys.single().id, Vault.s.hosts.single().keyId)
        Secrets.set(host.passwordAccount, null); connect(false); run("echo key-\$((40+2))", "key-42")
    }

    @Test fun refusals() {
        open(); tap("Test", true); waitFor("the question") { shown("First time connecting") }; ready(); answer("Cancel")
        waitFor("the refusal") { shown("didn't choose to trust") }; assertTrue("Cancel must not look like an attack", !text().contains("CHANGED"))
        ins.runOnMainSync { Vault.update { it.copy(knownHosts = listOf(KnownHost("$address:$port", "ssh-ed25519", "SHA256:wrong"))) } }
        tap("Try again"); waitFor("the warning about a changed key") { shown("CHANGED") }; picture("core changed key"); ins.runOnMainSync { Vault.update { it.copy(knownHosts = emptyList()) } }
        Secrets.set(host.passwordAccount, "wrong"); tap("Try again"); trust(); waitFor("the refused password", 40_000) { shown("didn't accept the password") }; picture("core refused password")
        answer("Cancel"); waitFor("the card again") { shown("Couldn't connect") }; tap("Close"); assertEquals(null, Sessions.active.value); assertTrue(Sessions.open.isEmpty())
    }

    /** No password is saved: it is asked for, kept in memory while the terminal is open, and saved only with "Remember it". */
    @Test fun asksForThePassword() {
        Secrets.set(host.passwordAccount, null); open(); tap("Test", true); trust(); password("wrong"); waitFor("the refused password", 40_000) { shown("didn't accept the password") }
        password(pw); waitFor("the connection") { s.connected.value }; assertEquals("not saved without a tick", null, Secrets.get(host.passwordAccount))
        ins.runOnMainSync { s.send("echo first-\$((1+1)); exit\n") }; waitFor("the end") { shown("Session ended") }; picture("core session ended")
        tap("Reconnect"); waitFor("a connection without a question") { s.connected.value }; assertTrue("the old text stays", text().contains("first-2")); run("echo second-\$((2+1))", "second-3")
        tap("Close session"); tap("Test", true); password("wrong"); waitFor("the refused password", 40_000) { shown("didn't accept the password") }
        tap("Remember it on this phone"); password(pw); waitFor("the connection") { s.connected.value }; waitFor("the password is saved") { Secrets.get(host.passwordAccount) == pw }
        tap("Close session"); tap("Test", true); waitFor("a connection without a question") { s.connected.value }
    }

    /** The question is taken back when the terminal is closed, and the next one still comes. */
    @Test fun closedWhileAsking() {
        Secrets.set(host.passwordAccount, null); open(); tap("Test", true); trust(); waitFor("the question") { shown("Password for") }
        ins.runOnMainSync { Sessions.close(s) }; waitFor("the question is gone") { !shown("Password for") }
        tap("Test", true); waitFor("the next question") { shown("Password for") }; answer("Cancel"); waitFor("back to the list") { Sessions.active.value == null && Sessions.open.isEmpty() }
    }

    /** The shell kills its own connection: first with the app on screen, then while the user is in another app, then the server only stops answering. */
    @Test fun lostConnections() {
        connect(); run("echo one-\$((0+1))", "one-1"); ins.runOnMainSync { s.send("printf '\\033[?1049h\\033[?25l'\n") }; waitFor("a full-screen program") { s.term.emulator.isAlternateBufferActive }
        ins.runOnMainSync { s.send("kill -9 \$PPID\n") }
        waitFor("the card") { shown("Connection lost") }; assertTrue(shown("closed after less than a minute")); picture("core connection lost")
        tap("Reconnect"); waitFor("the connection") { s.connected.value }; assertTrue("back on the normal screen", !s.term.emulator.isAlternateBufferActive); run("echo two-\$((1+1))", "two-2"); assertTrue(text().contains("one-1"))
        ins.runOnMainSync { s.send("(sleep 1; kill -9 \$PPID) &\n") }; val before = s.connections.intValue
        leaveAndReturn { waitFor("it is lost") { !s.connected.value } }; waitFor("it connects again on its own", 30_000) { s.connected.value && s.connections.intValue == before + 1 }; run("echo three-\$((2+1))", "three-3")
        ins.runOnMainSync { s.send("(sleep 1; kill -STOP \$PPID) &\n") }
        leaveAndReturn { Thread.sleep(2500) }; waitFor("it notices the silence and connects again", 40_000) { s.connections.intValue == before + 2 && s.connected.value }; run("echo four-\$((3+1))", "four-4")
        val same = s.connections.intValue; leaveAndReturn(); Thread.sleep(1500); assertEquals("a connection that works is left alone", same, s.connections.intValue); assertTrue(s.connected.value)
    }

    @Test fun connectByAddress() {
        ins.runOnMainSync { Vault.update { Snapshot() } }; open(); tap("Connections"); type("user@address", "ssh $user@$address -p $port"); tap("Connect"); trust()
        password("wrong"); waitFor("the refused password", 40_000) { shown("didn't accept the password") }; assertTrue("not saved before it works", Vault.s.hosts.isEmpty())
        tap("Remember it on this phone"); password(pw); waitFor("the connection") { s.connected.value }
        val h = Vault.s.hosts.single(); assertEquals(listOf(address, port, user), listOf(h.hostname, h.port, h.username)); waitFor("the password is saved") { Secrets.get(h.passwordAccount) == pw }; assertTrue(h.lastConnected != null)
        tap("Hide terminal"); assertTrue(shown("Active")); picture("core connections"); tap("Close session"); assertTrue(shown("Recent"))
        type("user@address", "$address:$port"); tap("Connect"); waitFor("the saved host is used") { s.connected.value && s.host.id == h.id }; assertEquals(1, Vault.s.hosts.size)
    }

    @Test fun checksForAITools() {
        connect(); tap("Add"); tap("Install AI tools"); waitFor("the server check", 40_000) { shown("RAM") }; picture("core AI tools"); assertTrue(shown("Choose tools to install"))
        assertTrue(shown("Claude Code")); tap("Back"); run("echo still-\$((4+1))", "still-5")
    }

    /** Longest time the main thread was busy while [block] ran. A tap waits that long. */
    private fun busiest(block: () -> Unit): Long {
        val main = Handler(Looper.getMainLooper()); var worst = 0L; var on = true
        fun beat() { val at = SystemClock.uptimeMillis(); main.post { worst = maxOf(worst, SystemClock.uptimeMillis() - at); if (on) main.postDelayed(::beat, 20) } }
        main.post(::beat); block(); on = false; return worst
    }

    @Test fun floodPasteAndResize() {
        connect(); run("stty -echo; echo ready", "ready")
        val began = SystemClock.uptimeMillis(); val wait = busiest { run("head -c 20000000 /dev/zero | tr '\\0' 'y' | fold -w 100; echo; echo flood-\$((1+1))", "flood-2", 180_000) }
        report("speed", listOf("20 MB of output: ${SystemClock.uptimeMillis() - began} ms, the longest wait for a tap: $wait ms")); assertTrue("taps waited $wait ms", wait < 1500)
        // Longer than every buffer on the way, into a program that doesn't read at first.
        val big = "z".repeat(3000) + "\n"
        val paste = busiest { ins.runOnMainSync { s.send("sleep 3; cat > /tmp/netssh-paste; wc -c < /tmp/netssh-paste\n") }; Thread.sleep(500); ins.runOnMainSync { repeat(70) { s.send(big) }; s.send("\u0004") }; waitFor("the pasted text", 60_000) { text().contains("210070") } }
        assertTrue("the app froze for $paste ms while pasting", paste < 1500)
        run("stty size; echo size-\$((2+1))", "size-3"); val e = s.term.emulator; assertTrue("the server knows the size", text().contains("${e.mRows} ${e.mColumns}"))
    }

    /** About four minutes with a line each second, while the app is in the background for a part of it. */
    @Test fun longSession() {
        connect(); val end = SystemClock.uptimeMillis() + 230_000
        ins.runOnMainSync { s.send("for i in \$(seq 1 220); do echo tick-\$i; sleep 1; done; echo all-\$((3+1))\n") }
        waitFor("some output", 30_000) { text().contains("tick-10") }; shell("input keyevent KEYCODE_HOME"); Thread.sleep(40_000)
        shell("am start -n com.picad.netssh/.MainActivity"); while (SystemClock.uptimeMillis() < end && !text().contains("all-4")) Thread.sleep(2000)
        assertTrue("it lost output", (1..220).all { text().contains("tick-$it") }); assertTrue(s.connected.value); run("echo still-\$((4+1))", "still-5")
        val mb = Runtime.getRuntime().let { (it.totalMemory() - it.freeMemory()) / 1_000_000 }; report("speed", listOf("Memory after a long session: $mb MB"))
    }

    @Test fun droppedNetwork() {
        connect()
        try {
            shell("cmd connectivity airplane-mode enable"); val began = SystemClock.uptimeMillis()
            val paste = busiest { Thread.sleep(2000); ins.runOnMainSync { s.send("x".repeat(100_000)) }; Thread.sleep(2000) }; assertTrue("the app froze for $paste ms", paste < 1500)
            waitFor("the app notices the dead connection", 260_000) { !s.connected.value }
            report("speed", listOf("A dropped network is noticed after ${(SystemClock.uptimeMillis() - began) / 1000} s")); assertTrue(text(), text().contains("lost") || text().contains("timed out", true) || text().contains("closed", true)); picture("core dropped network")
        } finally { shell("cmd connectivity airplane-mode disable") }
        Thread.sleep(15_000); assertTrue(shown("The server stopped answering")); tap("Reconnect"); waitFor("a new connection", 40_000) { s.connected.value }
    }

    @Test fun portForward() {
        ins.runOnMainSync { Vault.update { it.copy(forwards = listOf(PortForward(label = "ssh", hostId = "h", localPort = 18080, remoteHost = "127.0.0.1", remotePort = port), PortForward(label = "dead", hostId = "h", localPort = 18081, remoteHost = "127.0.0.1", remotePort = 1))) } }
        connect(); waitFor("the rule starts") { text().contains("localhost:18080") }
        repeat(3) { runCatching { Socket("127.0.0.1", 18081).use { it.soTimeout = 5000; it.getInputStream().read() } }; Socket("127.0.0.1", 18080).use { it.soTimeout = 10_000; assertTrue(it.getInputStream().bufferedReader().readLine().startsWith("SSH-2.0")) } }
        Socket("::1", 18080).use { it.soTimeout = 10_000; assertTrue("the other loopback address", it.getInputStream().bufferedReader().readLine().startsWith("SSH-2.0")) }
        tap("Close session"); Thread.sleep(1500); assertTrue("the port is closed with the session", runCatching { Socket("127.0.0.1", 18080).close() }.isFailure)
    }

    @Test fun remoteAndDynamicForwards() {
        val web = java.net.ServerSocket(0); val there = 20_000 + (port % 1000); kotlin.concurrent.thread(isDaemon = true) { while (true) { val c = runCatching { web.accept() }.getOrNull() ?: break; c.use { it.getOutputStream().write("from the phone\n".toByteArray()) } } }
        ins.runOnMainSync { Vault.update { it.copy(forwards = listOf(PortForward(label = "back", hostId = "h", localPort = there, remoteHost = "127.0.0.1", remotePort = web.localPort, kind = "remote"),
            PortForward(label = "taken", hostId = "h", localPort = port, remoteHost = "127.0.0.1", remotePort = 1, kind = "remote"), PortForward(label = "proxy", hostId = "h", localPort = 18090, remoteHost = "", remotePort = 0, kind = "dynamic"))) } }
        connect(); waitFor("the rules start") { text().contains("Test:$there") && text().contains("refused to open port $port") && text().contains("SOCKS5 proxy on localhost:18090") }
        run("for i in 1 2 3; do cat < /dev/tcp/127.0.0.1/$there; done; echo got-\$((3+2))", "got-5"); assertEquals(3, Regex("from the phone").findAll(text()).count())
        repeat(3) { Socket(java.net.Proxy(java.net.Proxy.Type.SOCKS, java.net.InetSocketAddress("127.0.0.1", 18090))).use { it.soTimeout = 10_000; it.connect(java.net.InetSocketAddress.createUnresolved("localhost", port)); assertTrue(it.getInputStream().bufferedReader().readLine().startsWith("SSH-2.0")) } }
        assertTrue("a port that is closed there", runCatching { Socket(java.net.Proxy(java.net.Proxy.Type.SOCKS, java.net.InetSocketAddress("127.0.0.1", 18090))).use { it.connect(java.net.InetSocketAddress.createUnresolved("localhost", 1)) } }.isFailure)
        tap("Close session"); Thread.sleep(1500); assertTrue("the port is closed with the session", runCatching { Socket("127.0.0.1", 18090).close() }.isFailure); web.close()
    }

    @Test fun files() {
        connect(); run("cd; rm -rf netssh-files; mkdir netssh-files; echo hello > netssh-files/a.txt; echo made-\$((5+1))", "made-6")
        tap("Add"); tap("SFTP Files"); waitFor("the file list") { shown("netssh-files") }; tap("netssh-files", true); waitFor("the folder") { shown("a.txt") }; picture("core files")
        tap("New folder"); type("Name", "sub"); tap("OK"); waitFor("the new folder") { shown("sub") }
        rule.onAllNodesWithContentDescription("More").onLast().performClick(); tap("Rename"); rule.onNode(hasSetTextAction()).performTextReplacement("b.txt"); tap("OK"); waitFor("the new name") { shown("b.txt") && !shown("a.txt") }
        rule.onAllNodesWithContentDescription("More").onLast().performClick(); tap("Delete"); ready(); tap("Delete"); waitFor("the file is gone") { !shown("b.txt") }
        tap("Back"); run("ls netssh-files; echo left-\$((6+1))", "left-7"); assertTrue(text().contains("sub"))
    }
}
