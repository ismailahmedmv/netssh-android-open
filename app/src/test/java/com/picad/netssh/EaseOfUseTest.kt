package com.picad.netssh

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.schmizz.sshj.connection.ConnectionException
import net.schmizz.sshj.transport.TransportException
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.ConnectException
import java.util.concurrent.TimeUnit

class EaseOfUseTest {
    // ---- Import hosts from a file ----

    private val config = """
        # my servers
        Host *
            User nobody
        Host web www
            HostName web.example.com
            User deploy
            Port 2222
        host=db
        	hostname = "db.example.com"
        Host *.internal !x
            User ghost
        Match host other
            User ghost
        Host pi
            Port 99999
        Host bad
            HostName not a host
    """.trimIndent()

    @Test fun readsAnSshConfig() {
        val r = importHosts(config, emptyList())
        assertEquals(listOf("web|web.example.com|deploy|2222", "db|db.example.com||22", "pi|pi||22"), r.new.map { "${it.label}|${it.hostname}|${it.username}|${it.port}" })
        assertEquals("Added 3 hosts", r.title); assertNull(r.message)
        assertEquals(r.new, importHosts(config.replace("\n", "\r\n"), emptyList()).new.mapIndexed { i, h -> h.copy(id = r.new[i].id) })
    }

    @Test fun saysWhatWasNotAdded() {
        val first = importHosts(config, emptyList()).new
        importHosts(config, first.take(1)).let { assertEquals("Added 2 hosts", it.title); assertEquals("1 was already in your list, so it was left as it is.", it.message) }
        importHosts(config, first.take(2)).let { assertEquals("Added 1 host", it.title); assertEquals("2 were already in your list, so they were left as they are.", it.message) }
        importHosts(config, first).let { assertEquals("Nothing new to add", it.title); assertEquals("All 3 hosts in this file are already in your list.", it.message); assertTrue(it.new.isEmpty()) }
        for (nothing in listOf(null, "", "hello", "Host *\n User x")) assertEquals("No hosts were found in this file", importHosts(nothing, first).title)
    }

    // ---- Connect by address ----

    @Test fun findsTheSavedHost() {
        val a = Host(label = "A", hostname = "example.com", username = "a"); val b = Host(label = "B", hostname = "example.com", username = "b"); val c = Host(label = "C", hostname = "c.example.com", port = 2222, username = "c")
        fun at(s: String, vararg h: Host) = h.toList().at(parseAddress(s))?.label
        assertEquals("B", at("b@EXAMPLE.com", a, b, c)); assertEquals("C", at("c.example.com:2222", a, b, c)); assertEquals("C", at("ssh c@c.example.com -p 2222", a, b, c))
        assertNull("two could be meant", at("example.com", a, b)); assertNull("another port", at("c.example.com", c)); assertNull("another user", at("root@example.com", a, b))
        assertNull("no user to connect with", at("example.com", a.copy(username = ""))); assertEquals("A", at("example.com", a.copy(username = "", identityId = "i")))
    }

    // ---- Why a session isn't connected ----

    @Test fun saysWhyItEnded() {
        assertEquals(SessionEnd(SessionEnd.Kind.FAILED, "Connection refused. Is SSH running on that port?"), SessionEnd.failed(ConnectException("x")))
        assertEquals(SessionEnd(SessionEnd.Kind.ENDED, "You were connected for 14 minutes."), SessionEnd.after(14 * 60_000L + 5, null))
        assertEquals(SessionEnd(SessionEnd.Kind.LOST, "The connection was closed after 1 minute."), SessionEnd.after(61_000, TransportException("Broken transport; encountered EOF")))
        assertEquals(SessionEnd(SessionEnd.Kind.LOST, "The server stopped answering after 1 hour."), SessionEnd.after(3_700_000, ConnectionException("Did not receive any keep-alive response for 15 seconds")))
        assertEquals("The server stopped answering after 2 days.", SessionEnd.after(49 * 3_600_000L, null, silent = true).message)
        assertEquals("less than a minute", SessionEnd.duration(59_999)); assertEquals("47 hours", SessionEnd.duration(47 * 3_600_000L))
    }

    // ---- Forwards ----

    @Test fun saysWhatAForwardDoes() {
        val f = PortForward(label = "x", hostId = "h", localPort = 8080, remoteHost = "10.0.0.5", remotePort = 80)
        assertEquals("localhost:8080 → 10.0.0.5:80 via Web", f.summary("Web")); assertEquals("Web:8080 → 10.0.0.5:80 via this phone", f.copy(kind = "remote").summary("Web"))
        assertEquals("SOCKS5 proxy on localhost:8080 via Web", f.copy(kind = "dynamic").summary("Web"))
    }

    /** Remote and dynamic forwards that an earlier test version kept without showing them come back, and nothing else does. */
    @Test fun showsTheForwardsThatWereHidden() {
        fun rec(id: String, kind: String?, deleted: Boolean = false, type: String = "forward") = Rec(type, id, 1, "d", deleted, if (deleted) null else buildJsonObject { put("label", id); kind?.let { put("kind", it) } })
        val ledger = listOf(rec("a", "remote"), rec("b", "dynamic"), rec("c", "local"), rec("d", null), rec("e", "remote", deleted = true), rec("f", "something new"), rec("g", "remote"), rec("h", "remote", type = "host"))
        assertEquals(listOf("a", "b"), AndroidVaultAdapter.hiddenForwards(ledger, setOf("forward/g")).map { it.id })
    }

    // ---- AI tools ----

    private val claude = AITool.all.first { it.id == "claude" }; private val gemini = AITool.all.first { it.id == "gemini" }

    @Test fun neverPutsAnOlderVersionBack() {
        fun v(s: String) = claude.isNewerThan(s)
        assertTrue(v("2.1.3 (Claude Code)")); assertTrue(v("1.99.999")); assertTrue(v("2.1")); assertFalse(v(claude.version!!)); assertFalse(v("2.1.9999")); assertFalse(v("2.2.0")); assertFalse(v("installed"))
        assertFalse("always the latest", AITool.all.first { it.id == "agy" }.isNewerThan("0.0.1"))
    }

    @Test fun readsWhatTheServerHas() {
        val s = AIServer("motd = hello\nOS=Linux\nARCH=x86_64\nDISTRO=Ubuntu 24.04.5 LTS\nMEM=7941\nCURL=1\nBASH=1\nNODE=v18.19.1\nHAVE_claude=2.1.3 (Claude Code)\n")
        assertTrue(s.supported); assertEquals("Ubuntu 24.04.5 LTS · x86_64 · 8 GB RAM · curl found", s.summary); assertEquals(mapOf("claude" to "2.1.3 (Claude Code)"), s.installed)
        assertTrue(s.canInstall(claude)); assertNull(s.warning(claude)); assertEquals("Needs Node.js 20 or newer (found v18.19.1)", s.blocker(gemini))
        val small = AIServer("OS=Linux\nMEM=900\nWGET=1\nHAVE_claude=9.0.0")
        assertEquals("Linux · 900 MB RAM · wget found", small.summary); assertEquals("Needs bash on the server (for example: apk add bash)", small.blocker(claude))
        assertEquals("This server has 900 MB RAM; Claude Code asks for 4 GB", small.warning(claude)); assertFalse(AIServer("OS=Linux\nCURL=1\nBASH=1\nHAVE_claude=9.0.0").canInstall(claude))
        assertEquals("Needs curl or wget on the server", AIServer("OS=Linux").blocker(claude)); assertFalse(AIServer("OS=FreeBSD").supported); assertFalse(AIServer("").supported)
    }

    @Test fun readsTheInstallOutput() {
        val seen = mutableListOf<String>(); val o = AIOutput { seen += it }
        listOf("\u001b[32mDownl", "oading\u001b[0m\n10%\r50%\r100%\r\n\n", "NETSSH_RC=0\nNETSSH_VERSION=2.1.352 (Claude Code)\nNETSSH_PATH_ADDED=~/.local/bin|~/.bashrc\nla", "st").forEach(o::feed); o.end()
        assertEquals(listOf("Downloading", "100%", "last"), seen); assertEquals("2.1.352 (Claude Code)", o.version); assertEquals("~/.local/bin" to "~/.bashrc", o.pathAdded)
        assertEquals("", AIOutput {}.version)
    }

    /** The scripts run in a real shell in an empty home folder, with a stand-in for the download. */
    @Test fun scriptsRun() {
        org.junit.Assume.assumeTrue(File("/bin/sh").exists())
        val home = File.createTempFile("home", "").apply { delete(); mkdirs() }; val bin = File(home, "bin").apply { mkdirs() }
        fun tool(name: String, text: String) = File(bin, name).apply { writeText("#!/bin/sh\n$text\n"); setExecutable(true) }
        // What the stand-in "downloads" is an install script that puts "claude" in ~/.local/bin.
        tool("curl", """echo 'mkdir -p "${'$'}HOME/.local/bin"; printf "#!/bin/sh\necho 2.1.352\n" > "${'$'}HOME/.local/bin/claude"; chmod +x "${'$'}HOME/.local/bin/claude"; echo "installed with ${'$'}*"'""")
        fun run(script: String): String {
            val p = ProcessBuilder("/bin/sh", "-c", AIShell.wrap(script)).redirectErrorStream(true).apply { environment().let { it["HOME"] = home.path; it["PATH"] = "$bin:/usr/bin:/bin"; it["SHELL"] = "/bin/bash" } }.start()
            p.outputStream.close(); return p.inputStream.bufferedReader().readText().also { assertTrue(p.waitFor(30, TimeUnit.SECONDS)); assertEquals(0, p.exitValue()) }
        }
        try {
            assertNull(AIServer(run(AIShell.check)).also { assertTrue(it.supported) }.installed["claude"])
            val seen = mutableListOf<String>(); val o = AIOutput { seen += it }; o.feed(run(AIShell.install(claude, true))); o.end()
            assertEquals("2.1.352", o.version); assertEquals("~/.local/bin" to "~/.bashrc", o.pathAdded); assertTrue("$seen", seen.any { it == "installed with ${claude.version}" })
            assertTrue(File(home, ".bashrc").readText().contains("export PATH=\"\$HOME/.local/bin:\$PATH\""))
            assertEquals("2.1.352", AIServer(run(AIShell.check)).installed["claude"])
            val again = AIOutput {}; again.feed(run(AIShell.install(claude, true))); again.end(); assertNull("added once", again.pathAdded); assertEquals(1, Regex("Added by NET SSH").findAll(File(home, ".bashrc").readText()).count())
        } finally { home.deleteRecursively() }
    }
}
