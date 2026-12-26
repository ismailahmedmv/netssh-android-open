package com.picad.netssh.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import java.time.ZoneOffset
import kotlin.test.*

class AppTest {
    @Test fun snippetVariables() {
        val s = "systemctl {{ACTION}} {{SERVICE}} && echo {{ACTION}} {{not this}} \${{x}}"
        assertEquals(listOf("ACTION", "SERVICE", "x"), com.picad.netssh.Snippet(name = "", script = s).variables)
        assertEquals("systemctl stop a\$1b && echo stop {{not this}} \$", fill(s, mapOf("ACTION" to "stop", "SERVICE" to "a\$1b")))
    }

    @Test fun timesInWords() {
        val now = java.time.Instant.parse("2026-12-26T12:00:00Z").toEpochMilli(); val min = 60_000L; val hour = 60 * min
        fun ago(ms: Long) = ago(now - ms, now, ZoneOffset.UTC)
        assertEquals(listOf("now", "now", "2 min ago", "1 hour ago", "5 hours ago", "yesterday", "yesterday", "3 days ago"),
            listOf(ago(-min), ago(30_000), ago(2 * min), ago(hour + min), ago(5 * hour), ago(13 * hour), ago(24 * hour), ago(3 * 24 * hour)))
        assertTrue("2026" in ago(9 * 24 * hour))
    }

    @Test fun addresses() {
        assertEquals("admin@203.0.113.10:22", com.picad.netssh.Host(hostname = "203.0.113.10", username = "admin").address)
        assertEquals("[fe80::1]:2222", com.picad.netssh.Host(hostname = "fe80::1", port = 2222).address)
        assertEquals(listOf("ED25519", "RSA", "ECDSA"), listOf("ssh-ed25519", "RSA", "ecdsa-sha2-nistp256").map(::keyType))
    }

    @Test fun oneCopyAtATime() {
        val dir = kotlin.io.path.createTempDirectory("netssh-lock").toFile()
        assertTrue(lock(dir))
        repeat(5) { System.gc(); Thread.sleep(50); assertFalse(lock(dir), "the lock is given up while the app runs") }
        held!!.release(); assertTrue(lock(dir)); held!!.release(); dir.deleteRecursively()
    }
}
@OptIn(ExperimentalTestApi::class)
class NavTest : PageTest() {
    @Test fun empty() = page({ HostsPage(app) }) { onNode(androidx.compose.ui.test.hasText("Hosts")).assertExists() ; shot("nav-empty") }
}
