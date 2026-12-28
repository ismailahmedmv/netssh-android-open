package com.picad.netssh

import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.transport.verification.PromiscuousVerifier
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The question about a password (SshLogin.kt), which the Android app shows. */
class PasswordAskerTest : SshTestBase() {
    private val asked = mutableListOf<PasswordQuestion>(); private val answers = ArrayDeque<PasswordAnswer?>(); private val remembered = mutableListOf<String>()
    private val asker = PasswordAsker({ h, pw -> remembered += "${h.id} $pw" }) { q -> asked += q; answers.removeFirst() }
    private fun signIn(h: Host, a: PasswordAsker = asker) = SSHClient().use { c -> c.addHostKeyVerifier(PromiscuousVerifier()); c.connect(h.hostname, h.port); logIn(c, h, a); assertTrue(c.isAuthenticated) }
    private fun answer(vararg pw: String, remember: Boolean = false) = pw.forEach { answers += PasswordAnswer(it, remember) }

    @Test fun asksWhenNothingIsSaved() {
        val h = saved(server().host("h"), null); val address = "127.0.0.1:${h.port}"
        assertFalse(asker.ready(h)); answer("nope", "pw"); signIn(h)
        assertEquals(listOf(PasswordQuestion("u", address, refused = false, remember = false), PasswordQuestion("u", address, refused = true, remember = false)), asked)
        assertEquals(emptyList(), remembered, "not saved without a tick")
        assertTrue(asker.ready(h)); signIn(h); assertEquals(2, asked.size, "the same session doesn't ask twice")
        asker.forget(); assertFalse(asker.ready(h))
    }

    @Test fun savesOnlyWhatWorked() {
        val h = saved(server().host("h"), null)
        answer("nope", "pw", remember = true); signIn(h); assertEquals(listOf("h pw"), remembered); assertTrue(asked[1].remember, "the tick stays")
        signIn(h); assertEquals(listOf("h pw"), remembered, "saved once")
    }

    @Test fun asksWhenTheSavedOneIsRefused() {
        val h = saved(server().host(), "old"); assertTrue(asker.ready(h)); answer("pw"); signIn(h); assertTrue(asked.single().refused)
    }

    @Test fun cancelStops() {
        val h = saved(server().host(), null); answers += null
        assertFailsWith<SignInCancelled> { signIn(h) }; assertFalse(asker.ready(h)); assertFalse(asker.again())
    }

    @Test fun keyOnlyServerIsNotAsked() {
        val h = saved(server().also { it.server.userAuthFactories = listOf(org.apache.sshd.server.auth.pubkey.UserAuthPublicKeyFactory.INSTANCE) }.host(), null)
        assertEquals("This server doesn't take a password. Edit the host and choose an SSH key.", assertFailsWith<SshError> { signIn(h) }.message); assertEquals(0, asked.size)
    }

    @Test fun refusedKeyIsNotHiddenByAQuestion() {
        val h = saved(server().host(keyId = newKey().id), null)
        assertTrue("did not accept the key" in assertFailsWith<SshError> { signIn(h) }.message!!); assertEquals(0, asked.size)
    }

    /** The server hangs up while the user is still typing: the answer isn't lost, and the next connection uses it without asking. */
    @Test fun answerAfterTheServerHungUp() {
        val sv = server(); val h = saved(sv.host(), null)
        val late = PasswordAsker({ _, _ -> }) { q -> asked += q; sv.server.activeSessions.forEach { it.close(true) }; Thread.sleep(300); PasswordAnswer("pw", false) }
        assertFailsWith<SshError> { signIn(h, late) }; assertTrue(late.again()); assertFalse(late.again(), "only once"); signIn(h, late); assertEquals(1, asked.size)
    }
}
