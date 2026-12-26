package com.picad.netssh

import io.sentry.SentryEvent
import io.sentry.protocol.Device
import io.sentry.protocol.Message
import io.sentry.protocol.SentryException
import io.sentry.protocol.SentryThread
import io.sentry.protocol.User
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A crash report must not carry anything that identifies the user or their servers. */
class CrashReportingTest {
    @Test fun serversAndPeopleAreRemoved() {
        listOf(
            "connect 203.0.113.10:22 failed" to "203.0.113.10",
            "connect 2001:db8:85a3::8a2e:370:7334 failed" to "370",
            "no route to db-1.prod.example.com" to "example",
            "no route to pi.local" to "pi",
            "sign-in as admin@web-server refused" to "admin",
            "open sftp://files.example.com/secret" to "secret",
            "no such file /storage/emulated/0/sam/id_ed25519" to "sam",
            "bad key ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIKtpR" to "AAAAC3",
            "-----BEGIN OPENSSH PRIVATE KEY-----\nb3BlbnNzaC1rZXk\n-----END OPENSSH PRIVATE KEY-----" to "b3Blbn",
        ).forEach { (text, secret) ->
            val clean = CrashReporting.clean(text)
            assertFalse(clean, clean.contains(secret))
            assertTrue(clean, clean.contains("[redacted]"))
        }
    }

    @Test fun whatFixesABugStays() {
        val text = "Attempt to invoke virtual method on a null object reference: index 3, size 2"
        assertEquals(text, CrashReporting.clean(text))
    }

    @Test fun aTwoLetterNameGoesOnlyAsAWholeWord() {
        assertEquals("ping [redacted] failed, [redacted]: no route", CrashReporting.redact("ping pi failed, PI: no route", "pi"))
    }

    @Test fun reportsLoseTheUserTheServerAndTheInstallation() {
        val event = SentryEvent().apply {
            user = User().apply { id = "install" }
            serverName = "phone"
            message = Message().apply { formatted = "to 203.0.113.10"; message = "to %s"; params = listOf("203.0.113.10") }
            exceptions = listOf(SentryException().apply { value = "timeout on web.example.com" })
            threads = listOf("sshj-Reader-web.example.com/203.0.113.10:22-1766770000000", "sshj-KeepAliveRunner-pi/<unresolved>:22-1766770000000", "sshj--pi/10.0.0.2:22-1766770000000", "main").map { SentryThread().apply { name = it } }
            contexts.setDevice(Device().apply { id = "install"; name = "Sam's Pixel"; model = "Pixel 8 Pro" })
        }
        val sent = CrashReporting.scrub(event)
        assertNull(sent.user)
        assertNull(sent.serverName)
        assertEquals("to [redacted]", sent.message?.formatted)
        assertNull(sent.message?.params)
        assertEquals("timeout on [redacted]", sent.exceptions?.single()?.value)
        assertEquals(listOf("sshj-Reader", "sshj-KeepAliveRunner", "sshj-", "main"), sent.threads!!.map { it.name })
        assertNull(sent.contexts.device?.id)
        assertNull(sent.contexts.device?.name)
        assertEquals("Pixel 8 Pro", sent.contexts.device?.model)
    }
}
