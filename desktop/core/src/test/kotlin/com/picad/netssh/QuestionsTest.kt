package com.picad.netssh

import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.transport.verification.PromiscuousVerifier
import org.apache.sshd.core.CoreModuleProperties
import org.apache.sshd.server.auth.password.UserAuthPasswordFactory
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Servers that take only "keyboard-interactive", which ask the questions themselves (SshLogin.kt). */
class QuestionsTest : SshTestBase() {
    private val asked = mutableListOf<PasswordQuestion>(); private val typed = ArrayDeque<String>()
    private val asker = PasswordAsker({ _, _ -> }) { q -> asked += q; PasswordAnswer(typed.removeFirst(), false) }
    /** Calls again when the server has to be, as SshLink does. */
    private fun signIn(h: Host, a: PasswordAsker?) { while (true) try { return once(h, a) } catch (e: SshError) { if (a?.again() != true) throw e } }
    private fun once(h: Host, a: PasswordAsker?) = SSHClient().use { c -> c.addHostKeyVerifier(PromiscuousVerifier()); c.connect(h.hostname, h.port); logIn(c, h, a); assertTrue(c.isAuthenticated) }
    private fun refusal(h: Host, a: PasswordAsker?) = assertFailsWith<SshError> { signIn(h, a) }.message!!

    @Test fun noQuestionNeedsNoPassword() {
        val sv = server().asks(emptyList()); val h = saved(sv.host("h"), null)
        assertFalse(asker.ready(h)); signIn(h, asker); signIn(h, null); assertEquals(0, asked.size)
        assertTrue(asker.ready(h), "it can connect again on its own"); assertFalse(asker.ready(h.copy(hostname = "other")), "not after an edit")
        signIn(saved(sv.host(), "pw"), null); signIn(saved(sv.host(keyId = newKey().id), null), null)
        assertEquals(List(4) { emptyList<String>() }, sv.answers.toList(), "no password was sent")
    }
    @Test fun passwordAsAnswer() {
        val sv = server().asks(listOf("Password: ")); signIn(saved(sv.host(), "pw"), null); signIn(saved(server().asks(listOf("Passwort:")).host(), "pw"), null)
        typed += listOf("nope", "pw"); signIn(saved(sv.host(), null), asker)
        assertEquals(listOf(false, true), asked.map { it.refused }); assertEquals(listOf("pw", "nope", "pw"), sv.answers.map { it.single() }, "nothing is answered before the user typed it")
    }
    @Test fun windowsSaysThatNothingIsSaved() { assertEquals("No password or key set for this host.", refusal(saved(server().asks(listOf("Password: ")).host(), null), null)) }
    @Test fun otherQuestionIsNamed() {
        val sv = server().asks(listOf("Verification code: ")); val want = "This server asks “Verification code:” when you sign in. NET SSH can only answer the question for your password for now."
        assertEquals(want, refusal(saved(sv.host(), "pw"), null)); assertEquals(want, refusal(saved(sv.host(), null), asker)); assertEquals(0, asked.size + sv.answers.size)
    }
    @Test fun refusedWithoutAQuestion() {
        val sv = server().asks(null)
        for (pw in listOf("pw", null)) assertEquals("This server doesn't take a password. Edit the host and choose an SSH key.", refusal(saved(sv.host(), pw), asker))
        assertEquals(0, asked.size)
    }
    /** Go's SSH library takes the next login on a connection for the missing answer, so there must not be one. */
    @Test fun neverGoesOnAfterAnOpenQuestion() {
        val sv = server().asks(listOf("Password: ")); val h = saved(sv.host(), null); typed += "pw"
        assertFailsWith<SshError> { once(h, asker) }; assertEquals(0, sv.answers.size); assertTrue(asker.again()); once(h, asker); assertEquals(1, asked.size)
    }
    @Test fun anEditedHostAsksAgain() {
        val sv = server().asks(listOf("Password: ")); val h = saved(sv.host("h"), null); typed += "pw"; signIn(h, asker); assertTrue(asker.ready(h))
        val other = server().asks(listOf("Password: ")); val moved = h.copy(port = other.port); assertFalse(asker.ready(moved))
        typed += "pw"; signIn(moved, asker); assertEquals(2, asked.size)
    }
    @Test fun whatIsAPassword() {
        for (q in listOf("Password: ", "Passwort:", "(u@host) Password for u@host:")) assertTrue(Questions.isPassword(q, echo = false, sure = false), q)
        for (q in listOf("Verification code: ", "One-time password: ", "Enter token:")) assertFalse(Questions.isPassword(q, echo = false, sure = false), q)
        assertFalse(Questions.isPassword("PIN: ", echo = false, sure = true)); assertFalse(Questions.isPassword("Password: ", echo = true, sure = false))
    }
    /** The password is right, and a key or the server's own question comes on top. */
    @Test fun secondStep() {
        fun two(methods: String) = server().also { it.asks(listOf("PIN: ")); it.server.userAuthFactories = it.server.userAuthFactories + UserAuthPasswordFactory.INSTANCE; CoreModuleProperties.AUTH_METHODS.set(it.server, methods) }
        two("password,keyboard-interactive").let { sv -> assertTrue("“PIN:”" in refusal(saved(sv.host(), "pw"), asker)); assertEquals(0, sv.answers.size) }
        assertTrue("accepted the password but also wants an SSH key" in refusal(saved(two("password,publickey").host(), "pw"), asker)); assertEquals(0, asked.size)
    }

    @Test fun refusedKey() { val h = saved(server().asks(listOf("Password: ")).host(keyId = newKey().id), null); assertTrue("did not accept the key" in refusal(h, asker)); assertEquals(0, asked.size) }

    @Test fun jumpHostThatNeedsNothing() {
        val gate = saved(server().asks(emptyList()).host("gate"), null); val inner = server()
        connected(saved(inner.host(jump = gate.id))).let { it.type("hi\n"); it.readTo("<hi>") }
        val k = newKey(); KeyInstaller.install(saved(inner.host(jump = gate.id), null), "u", "pw", k).let { assertTrue(it.verified, it.message) }
    }
    @Test fun jumpHostIsNamed() {
        val gate = saved(server().asks(listOf("Password: ")).host("gate").copy(label = "Relay"), null)
        assertEquals("Jump host Relay: No password or key set for this host.", failed(saved(server().host(jump = gate.id))))
    }
}
