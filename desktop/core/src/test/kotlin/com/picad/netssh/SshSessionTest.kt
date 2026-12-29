package com.picad.netssh

import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SshSessionTest : SshTestBase() {
    @Test fun passwordLoginShellEchoAndExit() {
        val sv = server(); val s = started(saved(sv.host()))
        val first = s.readTo("ready 100x30")
        assertTrue("Connecting to 127.0.0.1" in first)
        assertEquals("xterm-256color", sv.term["TERM"])
        assertNotNull(s.client)
        s.type("hello é\n"); s.readTo("<hello é>")
        s.type("exit\n"); s.readTo("[Session closed]"); assertEquals(-1, s.output.read())
        assertEquals(SessionStatus.DISCONNECTED, s.status.value); assertNull(s.error.value); assertNull(s.client)
        s.type("late"); s.resize(5, 5)   // must not throw
    }

    @Test fun keyLogin() {
        val sv = server(password = null); val k = newKey(); sv.authorize(k)
        connected(saved(sv.host(keyId = k.id), null))
    }

    @Test fun encryptedKeyLogin() {
        val sv = server(password = null)
        val k = SshKey(label = "enc", type = "ssh-ed25519", publicKey = LOCKED_PUB); secrets[k.secretAccount] = lockedKey; secrets[k.passphraseAccount] = "påss word"
        Vault.update { it.copy(keys = listOf(k)) }; sv.authorize(k)
        connected(saved(sv.host(keyId = k.id), null))
        secrets[k.passphraseAccount] = "nope"
        assertTrue("passphrase" in failed(Vault.s.hosts[0]))
    }

    @Test fun refusedKeyFallsBackToPassword() {
        val sv = server(); val h = saved(sv.host(keyId = newKey().id)); connected(h)
        secrets[h.passwordAccount] = "wrong"
        failed(h).let { assertTrue("did not accept the key" in it && "password was not accepted either" in it, it) }
        secrets.remove(h.passwordAccount)
        failed(h).let { assertTrue("did not accept the key" in it && "No password is saved" in it, it) }
    }

    @Test fun identityFromAnAppleDevice() {
        val sv = server(); val k = newKey(); sv.authorize(k)
        val id = Identity("i1", "Shared", "u", null); Vault.update { it.copy(identities = listOf(id, Identity("i2", "Key", "u", k.id))) }
        val h = saved(sv.host().copy(username = "", identityId = "i1"), null)
        assertEquals("No password or key set for this host.", failed(h))
        secrets[id.passwordAccount] = "pw"; connected(h)
        val before = sv.logins.get(); connected(h.copy(identityId = "i2")); assertEquals(before, sv.logins.get(), "the key was enough")
        assertEquals("Login failed. Check the username and password.", failed(h.copy(username = "other")), "the host's own username comes first")
    }

    @Test fun missingPrivateKeyFallsBackToPassword() {
        val sv = server(); val k = newKey(); secrets.remove(k.secretAccount)
        connected(saved(sv.host(keyId = k.id)))
    }

    @Test fun wrongPasswordAndNothingSaved() {
        val sv = server()
        assertEquals("Login failed. Check the username and password.", failed(saved(sv.host(), "wrong")))
        assertEquals("No password or key set for this host.", failed(saved(sv.host(), null)))
    }

    @Test fun errorsAreSentences() {
        val h = Host(hostname = "127.0.0.1", port = freePort(), username = "u"); saved(h)
        assertEquals("Connection refused. Is SSH running on that port?", failed(h))
        ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { web ->
            thread(isDaemon = true) { runCatching { web.accept().use {
                // Reads what the app sends before closing: Windows drops the answer when unread data is left.
                it.getOutputStream().write("HTTP/1.1 400 Bad\r\n\r\n".toByteArray()); it.shutdownOutput(); it.getInputStream().readAllBytes()
            } } }
            assertTrue("SSH server" in failed(h.copy(port = web.localPort)))
        }
        assertTrue("jump host" in failed(h.copy(jumpHostId = "gone")))
    }

    @Test fun largeOutputArrivesWhole() {
        val sv = server(); val s = connected(saved(sv.host())); s.readTo("ready 100x30\n")
        val n = 6_000_000; s.type("big $n\n")
        Thread.sleep(200)   // let the pipe fill: it must hold back, not grow
        assertTrue(s.output.available() < 400_000)
        assertContentEquals(big(n), s.output.readNBytes(n))
    }

    @Test fun deadReaderDoesNotBreakTheOutput() {
        val sv = server(); val s = connected(saved(sv.host()))
        thread { s.output.read() }.join()
        val stuck = thread { runCatching { while (true) s.output.read() } }; Thread.sleep(50); stuck.interrupt(); stuck.join()
        s.type("still here\n"); s.readTo("<still here>")
    }

    @Test fun resizeReachesTheServer() {
        val sv = server(); val s = connected(saved(sv.host())); s.readTo("ready 100x30")
        s.resize(100, 30); s.resize(0, 0); s.resize(132, 43); s.readTo("resized 132x43")
    }

    @Test fun startupSnippetThenWhatWasTypedEarly() {
        val sv = server(); val sn = Snippet(name = "s", script = "one\r\ntwo"); Vault.update { it.copy(snippets = listOf(sn)) }
        val s = session(saved(sv.host(snippet = sn.id))); s.type("three\n"); s.start(80, 24)
        s.readTo("<three>").let { assertTrue(it.indexOf("<one>") in 0 until it.indexOf("<two>") && it.indexOf("<two>") < it.indexOf("<three>"), it) }
    }

    @Test fun startupSnippetThatAsksForValuesIsNotRun() {
        val sv = server(); val sn = Snippet(name = "s", script = "rm {{file}} {{ x }} {{file}}"); assertEquals(listOf("file"), sn.variables)
        Vault.update { it.copy(snippets = listOf(sn)) }
        val s = connected(saved(sv.host(snippet = sn.id))); s.type("hello\n")
        s.readTo("<hello>").let { assertTrue("not run: it asks for file" in it && "<rm" !in it, it) }
    }

    /** The terminal view applies the setting; a second mapping here would undo Ctrl+Backspace. */
    @Test fun backspaceSettingDoesNotChangeBytes() {
        val sv = server(); Vault.update { it.copy(settings = it.settings.copy(backspaceCtrlH = true)) }
        val s = connected(saved(sv.host())); s.type("a\u007f\n"); s.readTo("<a\u007f>")
    }

    @Test fun portForwardWorksAndFreesItsPort() {
        val sv = server(); val h = saved(sv.host()); val port = freePort(); val off = freePort(); val taken = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).andClose()
        val echo = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).andClose()
        thread(isDaemon = true) { runCatching { while (true) echo.accept().let { c -> thread(isDaemon = true) { c.use { it.getInputStream().copyTo(it.getOutputStream()) } } } } }
        val dead = freePort(); val deadLocal = freePort()
        Vault.update { it.copy(forwards = listOf(PortForward(label = "e", hostId = h.id, localPort = port, remoteHost = "127.0.0.1", remotePort = echo.localPort),
            PortForward(label = "off", hostId = h.id, localPort = off, remoteHost = "127.0.0.1", remotePort = 1, enabled = false),
            PortForward(label = "dead", hostId = h.id, localPort = deadLocal, remoteHost = "127.0.0.1", remotePort = dead),
            PortForward(label = "taken", hostId = h.id, localPort = taken.localPort, remoteHost = "127.0.0.1", remotePort = 1))) }
        val s = started(h); s.readTo("Port ${taken.localPort}: already in use")
        // A refused target closes that connection only; the next ones still get an answer.
        repeat(2) { Socket("127.0.0.1", deadLocal).use { assertEquals(-1, runCatching { it.getInputStream().read() }.getOrDefault(-1)) } }
        val data = big(300_000)
        repeat(2) { Socket("127.0.0.1", port).use { c ->
            thread(isDaemon = true) { c.getOutputStream().write(data); c.shutdownOutput() }
            assertContentEquals(data, c.getInputStream().readAllBytes())
        } }
        assertFailsWith<java.io.IOException> { Socket("127.0.0.1", off).close() }
        val idle = Socket("127.0.0.1", port).andClose()
        s.close()
        ServerSocket(port, 5, InetAddress.getByName("127.0.0.1")).close()
        idle.soTimeout = 5000; assertEquals(-1, runCatching { idle.getInputStream().read() }.getOrElse { if (it is java.net.SocketTimeoutException) throw it; -1 })
    }

    @Test fun jumpHost() {
        val jump = server(); val target = server(); val j = saved(jump.host())
        val h = saved(target.host(jump = j.id)); val s = connected(h)
        s.type("via\n"); s.readTo("<via>")
        assertEquals(1, jump.server.activeSessions.size); assertEquals(1, target.server.activeSessions.size)
        assertEquals(setOf("127.0.0.1:${jump.port}", "127.0.0.1:${target.port}"), Vault.s.knownHosts.map { it.host }.toSet())
        s.close(); until("both closed") { jump.server.activeSessions.isEmpty() && target.server.activeSessions.isEmpty() }
        secrets[j.passwordAccount] = "wrong"
        assertTrue(failed(h).startsWith("Jump host test: Login failed."))
        secrets[j.passwordAccount] = "pw"
        assertTrue("jump host could not reach" in failed(saved(h.copy(id = newId(), port = freePort()))))
    }

    @Test fun closeWhileConnecting() {
        // Accepts the connection but never says anything.
        ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { silent ->
            val s = started(saved(Host(hostname = "127.0.0.1", port = silent.localPort, username = "u")))
            silent.accept().use { peer ->
                s.close(); s.close()
                assertEquals(SessionStatus.DISCONNECTED, s.status.value); assertNull(s.error.value)
                s.output.readAllBytes()
                peer.soTimeout = 5000; peer.getInputStream().readAllBytes()   // our side really hung up
            }
        }
        val never = session(saved(Host(hostname = "127.0.0.1"))); never.close(); never.start(80, 24); assertEquals(-1, never.output.read())
    }

    @Test fun silentServerTimesOut() {
        SshLink.silenceMs = 300
        try {
            ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { silent ->
                val h = saved(Host(hostname = "127.0.0.1", port = silent.localPort, username = "u")); assertTrue("timed out" in failed(h))
                val jump = server(); saved(jump.host("j")); connected(jump.host("j"))   // so its key is known
                assertTrue("timed out" in failed(h.copy(jumpHostId = "j")))
                until("jump connection closed") { jump.server.activeSessions.size == 1 }
            }
        } finally { SshLink.silenceMs = 25_000 }
    }

    @Test fun closeAtRandomMoments() {
        val sv = server(); val h = saved(sv.host())
        repeat(25) { i -> val s = started(h); Thread.sleep(i * 4L); s.close(); s.output.readAllBytes(); assertNull(s.error.value) }
        until("no connections left") { sv.server.activeSessions.isEmpty() }
        until("no threads left") { Thread.getAllStackTraces().keys.none { it.name.startsWith("ssh-") || it.name.startsWith("sshj-Keep") } }
    }

    @Test fun closeWithFullOutputUnblocksEverything() {
        val sv = server(); val s = connected(saved(sv.host())); s.type("big 5000000\n")
        until("pipe full") { s.output.available() >= 256 * 1024 }
        s.close(); s.output.readAllBytes(); until("server side closed") { sv.server.activeSessions.isEmpty() }
    }

    @Test fun lostConnection() {
        val sv = server(); val s = connected(saved(sv.host())); s.readTo("ready")
        sv.server.stop(true)
        s.output.readAllBytes(); assertEquals(SessionStatus.DISCONNECTED, s.status.value); assertNotNull(s.error.value)
    }
}

class SshHostKeyTest : SshTestBase() {
    @Test fun unknownKeyRefused() {
        val sv = server(); val h = saved(sv.host()); HostKeys.asker = HostKeyAsker { questions += it; false }
        assertTrue("was not accepted" in failed(h))
        assertEquals("127.0.0.1:${sv.port}", questions.single().host); assertFalse(questions.single().changed)
        assertTrue(Vault.s.knownHosts.isEmpty()); assertEquals(0, sv.logins.get())
    }

    @Test fun acceptedOnceThenRemembered() {
        val sv = server(); val h = saved(sv.host()); connected(h); connected(h)
        assertEquals(1, questions.size); val k = Vault.s.knownHosts.single()
        assertEquals("ssh-rsa", k.type); assertEquals(questions[0].fingerprint, k.fingerprint)
        // Two sessions at once ask once.
        Vault.update { it.copy(knownHosts = emptyList()) }; questions.clear()
        listOf(started(h), started(h)).forEach { s -> until("connected") { s.status.value == SessionStatus.CONNECTED } }
        assertEquals(1, questions.size); assertEquals(1, Vault.s.knownHosts.size)
    }

    @Test fun changedKeyAlwaysRefused() {
        val sv = server(); val old = KnownHost("127.0.0.1:${sv.port}", "ssh-rsa", "SHA256:old"); Vault.update { it.copy(knownHosts = listOf(old)) }
        assertTrue("CHANGED" in failed(saved(sv.host())))   // though the asker says yes
        until("told") { questions.size == 1 }; assertTrue(questions[0].changed)
        assertEquals(listOf(old), Vault.s.knownHosts); assertEquals(0, sv.logins.get())
    }

    @Test fun serverWithSeveralKeysDoesNotLookChanged() {
        val rsa = rsaPair(); val ec = ecPair(); val sv = server(rsa, ec)
        for (k in listOf(rsa, ec)) {
            val (type, fp) = KeyGen.fingerprint(k.public)
            Vault.update { it.copy(knownHosts = listOf(KnownHost("127.0.0.1:${sv.port}", type, fp))) }
            connected(saved(sv.host()))
        }
        assertTrue(questions.isEmpty())
    }

    @Test fun closeWhileTheQuestionIsOpen() {
        val sv = server(); val asked = CountDownLatch(1); val gone = CountDownLatch(1)
        HostKeys.asker = HostKeyAsker { asked.countDown(); try { Thread.sleep(60_000); true } finally { gone.countDown() } }
        val s = started(saved(sv.host())); assertTrue(asked.await(10, TimeUnit.SECONDS))
        s.close(); s.output.readAllBytes()
        assertTrue(gone.await(5, TimeUnit.SECONDS)); assertTrue(Vault.s.knownHosts.isEmpty())
        until("connection dropped") { sv.server.activeSessions.isEmpty() }
        // The next question isn't held up by the abandoned one.
        HostKeys.asker = HostKeyAsker { true }; connected(saved(sv.host()))
    }
}
