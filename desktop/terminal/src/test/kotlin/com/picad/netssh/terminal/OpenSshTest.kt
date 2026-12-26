package com.picad.netssh.terminal

import com.picad.netssh.*
import org.junit.Assume.assumeTrue
import java.awt.Robot
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import javax.imageio.ImageIO
import javax.swing.JFrame
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The whole way through, against a real OpenSSH server on this computer. Runs only with NETSSH_SSHD=/usr/sbin/sshd and a display. */
class OpenSshTest {
    private fun freePort() = ServerSocket(0).use { it.localPort }
    private fun run(vararg c: String) { val p = ProcessBuilder(*c).redirectErrorStream(true).start(); val o = p.inputStream.bufferedReader().readText(); assertEquals(0, p.waitFor(), o) }

    @Test fun terminalForwardAndSftp() {
        val sshd = System.getenv("NETSSH_SSHD"); assumeTrue("NETSSH_SSHD not set", sshd != null); needsDisplay()
        val dir = Files.createTempDirectory("netssh-openssh").toFile()
        val key = KeyGen.ed25519("test"); val port = freePort(); val local = freePort()
        for (t in listOf("rsa", "ecdsa", "ed25519")) run("ssh-keygen", "-q", "-t", t, "-N", "", "-f", "$dir/host_$t")
        File(dir, "authorized").writeText(key.publicKey + "\n")
        val config = File(dir, "config").apply { writeText("""
            Port $port
            ListenAddress 127.0.0.1
            HostKey $dir/host_rsa
            HostKey $dir/host_ecdsa
            HostKey $dir/host_ed25519
            AuthorizedKeysFile $dir/authorized
            PasswordAuthentication no
            PermitRootLogin yes
            StrictModes no
            PidFile none
            Subsystem sftp internal-sftp
        """.trimIndent() + "\n") }
        val server = ProcessBuilder(sshd, "-D", "-e", "-f", config.path).redirectErrorStream(true).redirectOutput(File(dir, "log")).start()
        try {
            waitFor("sshd") { runCatching { Socket("127.0.0.1", port).close() }.isSuccess }
            Secrets.init(File(dir, "app"), protectorFor(File(dir, "app"))); Vault.init(File(dir, "app"))
            val k = SshKey(label = "test", type = "ed25519", publicKey = key.publicKey); Secrets.set(k.secretAccount, key.privatePem)
            val h = Host(label = "Test", hostname = "127.0.0.1", port = port, username = System.getProperty("user.name"), keyId = k.id)
            Vault.update { it.copy(hosts = listOf(h), keys = listOf(k), forwards = listOf(PortForward(label = "f", hostId = h.id, localPort = local, remoteHost = "127.0.0.1", remotePort = port))) }

            var asked = 0; HostKeys.asker = HostKeyAsker { asked++; true }
            open(h) { s, v, f ->
                v.runText("stty size; echo sum-$((6*7))")
                waitFor("command output") { "sum-42" in text(v) }
                assertTrue("${v.rows.value} ${v.columns.value}" in text(v), "the server has the real size:\n" + text(v))
                edt { f.setSize(700, 400) }; waitFor("resize") { v.columns.value < 90 }
                v.runText("clear; stty size; ls --color=always /"); waitFor("new size") { "${v.rows.value} ${v.columns.value}" in text(v) }
                System.getenv("NETSSH_SHOTS")?.let { Thread.sleep(500); ImageIO.write(Robot().createScreenCapture(edt { f.bounds }), "png", File(it, "openssh.png")) }
                assertTrue(Socket("127.0.0.1", local).use { it.getInputStream().bufferedReader().readLine() }.startsWith("SSH-2.0-OpenSSH"), "port forward")
                val data = ByteArray(3_000_000) { (it * 31 % 251).toByte() }; val a = File(dir, "a").apply { writeBytes(data) }; val b = File(dir, "b")
                SftpFiles.open(s).use { x -> assertTrue(x.upload(a, "$dir/up", { false }, { _, _ -> })); assertTrue(x.download("$dir/up", b, { false }, { _, _ -> })) }
                assertContentEquals(data, b.readBytes())
            }
            assertEquals(1, asked)
            HostKeys.asker = HostKeyAsker { asked++; false }
            open(h) { _, _, _ -> }
            assertEquals(1, asked, "a known server isn't asked about again")
            waitFor("forward port freed") { runCatching { ServerSocket(local).close() }.isSuccess }
        } finally { HostKeys.asker = HostKeyAsker { false }; server.destroy(); server.waitFor(); dir.deleteRecursively() }
    }

    private fun text(v: TerminalView) = v.widget.terminalTextBuffer.let { b -> b.lock(); try { b.getScreenLines() } finally { b.unlock() } }

    private fun open(h: Host, use: (SshSession, TerminalView, JFrame) -> Unit) {
        val s = SshSession(h)
        val (v, f) = edt { val v = TerminalView(s, Settings()); v to JFrame().apply { setSize(900, 560); add(v.component); isVisible = true } }
        try {
            waitFor("connect: ${s.error.value}") { s.status.value != SessionStatus.CONNECTING }
            assertNull(s.error.value); assertEquals(SessionStatus.CONNECTED, s.status.value)
            use(s, v, f)
        } finally { edt { v.dispose(); f.dispose() } }
        waitFor("end") { s.status.value == SessionStatus.DISCONNECTED }
    }
}
