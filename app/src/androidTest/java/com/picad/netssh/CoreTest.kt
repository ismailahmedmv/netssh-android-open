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
    private lateinit var host: Host

    @Before fun server() {
        assumeTrue("needs the test server", port > 0)
        host = Host(id = "h", label = "Test", hostname = "10.0.2.2", port = port, username = user)
        ins.runOnMainSync { Secrets.set(host.passwordAccount, pw); Vault.update { Snapshot(hosts = listOf(host)) } }
    }
    private val s get() = Sessions.active.value!!
    private fun text() = Sessions.active.value?.term?.emulator?.screen?.transcriptText.orEmpty()
    private fun connect(trust: Boolean = true) {
        open(); tap("Test", true)
        if (trust) { waitFor("the question about the host key") { shown("can't be established") }; ready(); tap("Trust & Save") }
        waitFor("the connection") { s.connected.value }
    }
    private fun run(cmd: String, answer: String, ms: Long = 20_000) { ins.runOnMainSync { s.send(cmd + "\n") }; waitFor("answer to $cmd", ms) { text().contains(answer) } }

    @Test fun passwordThenKey() {
        connect(); run("echo \$((6*7))x", "42x"); picture("core connected")
        tap("Close session"); tap("Keychain"); tap("Add key"); tap("Generate Ed25519 key"); type("Label", "test-key"); tap("OK"); tap("Add to a server", true); answer("Add key")
        waitFor("the key is installed", 40_000) { shown("Key login verified") }; picture("core key installed"); tap("Done")
        assertEquals("the host uses the key now", Vault.s.keys.single().id, Vault.s.hosts.single().keyId)
        Secrets.set(host.passwordAccount, null); connect(false); run("echo key-\$((40+2))", "key-42")
    }

    @Test fun refusals() {
        open(); tap("Test", true); waitFor("the question") { shown("can't be established") }; ready(); tap("Cancel")
        waitFor("the refusal") { text().contains("was not accepted") }; assertTrue("Cancel must not look like an attack", !text().contains("CHANGED"))
        ins.runOnMainSync { Sessions.close(s); Vault.update { it.copy(knownHosts = listOf(KnownHost("10.0.2.2:$port", "ssh-ed25519", "SHA256:wrong"))) } }
        tap("Test", true); waitFor("the warning about a changed key") { text().contains("CHANGED") }; picture("core changed key"); ins.runOnMainSync { Sessions.close(s); Vault.update { it.copy(knownHosts = emptyList()) } }
        Secrets.set(host.passwordAccount, "wrong"); tap("Test", true); waitFor("the question") { shown("can't be established") }; ready(); tap("Trust & Save"); waitFor("the refused password", 40_000) { text().contains("Login failed") }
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
        Thread.sleep(15_000); ins.runOnMainSync { Sessions.close(s) }; tap("Test", true); waitFor("a new connection", 40_000) { s.connected.value }
    }

    @Test fun portForward() {
        ins.runOnMainSync { Vault.update { it.copy(forwards = listOf(PortForward(label = "ssh", hostId = "h", localPort = 18080, remoteHost = "127.0.0.1", remotePort = port), PortForward(label = "dead", hostId = "h", localPort = 18081, remoteHost = "127.0.0.1", remotePort = 1))) } }
        connect(); waitFor("the rule starts") { text().contains("localhost:18080") }
        repeat(3) { runCatching { Socket("127.0.0.1", 18081).use { it.soTimeout = 5000; it.getInputStream().read() } }; Socket("127.0.0.1", 18080).use { it.soTimeout = 10_000; assertTrue(it.getInputStream().bufferedReader().readLine().startsWith("SSH-2.0")) } }
        Socket("::1", 18080).use { it.soTimeout = 10_000; assertTrue("the other loopback address", it.getInputStream().bufferedReader().readLine().startsWith("SSH-2.0")) }
        tap("Close session"); Thread.sleep(1500); assertTrue("the port is closed with the session", runCatching { Socket("127.0.0.1", 18080).close() }.isFailure)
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
