package com.picad.netssh

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The same cases as in the iPhone app's ConnectionTests, which also run the script itself. */
class DesktopCheckTest {
    private fun told(r: DesktopCheck.Result) = when (r) {
        is DesktopCheck.Result.Shared -> "shared ${r.port}${if (r.open) " open" else ""}"
        is DesktopCheck.Result.Ready -> "ready ${r.screen.display} ${r.screen.desktop} ${r.screen.authority}"
        is DesktopCheck.Result.Install -> "install ${r.screen.display} ${r.screen.desktop} ${r.screen.authority} ${r.command ?: "?"}${if (r.admin) " admin" else ""}"
        DesktopCheck.Result.MacOff -> "mac off"
        DesktopCheck.Result.Wayland -> "wayland"
        DesktopCheck.Result.NoDesktop -> "no desktop"
        DesktopCheck.Result.NotSupported -> "not supported"
    }

    @Test fun cases() {
        val all = javaClass.getResource("/desktop-check.txt")!!.readText().split("## ").drop(1)
        assertTrue(all.size > 10)
        for (c in all) {
            val name = c.substringBefore("\n"); val rest = c.substringAfter("\n")
            assertEquals(rest.substringAfterLast("=> ").trim(), told(DesktopCheck(rest.substringBeforeLast("=> ")).result), name)
        }
    }

    @Test fun scriptRuns() {
        if (System.getProperty("os.name") != "Linux") return
        val p = ProcessBuilder("sh", "-c", DesktopCheck.SCRIPT).start(); val out = p.inputStream.bufferedReader().readText()
        assertEquals("", p.errorStream.bufferedReader().readText()); assertEquals(0, p.waitFor())
        assertTrue(out.startsWith("OS=Linux\n"), out); assertEquals("Linux", DesktopCheck(out).os)
    }
}
