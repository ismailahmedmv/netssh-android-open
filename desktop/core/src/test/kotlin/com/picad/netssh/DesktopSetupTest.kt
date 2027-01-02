package com.picad.netssh

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the commands do on a server is tested in the iPhone app's ConnectionTests (test_desktop_setup), with the same scripts. */
class DesktopSetupTest {
    private val scripts = mapOf(
        "start" to DesktopSetup.startScript(DesktopCheck.Screen(":7", "XFCE", "/home/it's me/.Xauthority"), 5905, true),
        "look" to DesktopSetup.startScript(null, null, false),
        "install" to DesktopSetup.installScript("sudo apt-get install x11vnc", true), "undo" to DesktopSetup.undoScript(listOf("x11vnc", "libvncserver1"), false, false), "check" to DesktopCheck.SCRIPT)

    @Test fun scriptsAreSound() {
        System.getenv("NETSSH_SCRIPTS")?.let { d -> for ((n, s) in scripts) File(d, n).writeText(s + "\n") }   // to compare them with the iPhone app's
        if (System.getProperty("os.name") != "Linux") return
        for ((name, s) in scripts) { val p = ProcessBuilder("sh", "-n", "-c", s).redirectErrorStream(true).start(); assertEquals("", p.inputStream.bufferedReader().readText(), name); assertEquals(0, p.waitFor(), name) }
    }
    @Test fun answers() {
        assertEquals(DesktopSetup.Answer.Ok(listOf("libvncserver1", "x11vnc")), DesktopSetup.answer("Setting up\nSETUP=libvncserver1 x11vnc \nNETSSH=ok\n"))
        assertEquals(DesktopSetup.Answer.Password, DesktopSetup.answer("NETSSH=password")); assertEquals(DesktopSetup.Answer.Wrong, DesktopSetup.answer("NETSSH=wrong")); assertEquals(DesktopSetup.Answer.Denied, DesktopSetup.answer("NETSSH=denied"))
        assertEquals(DesktopSetup.Answer.Failed("E: no such package"), DesktopSetup.answer("E: no such package\nNETSSH=failed\n"))
        assertEquals(DesktopSetup.Running(5901, "abcdEFGH"), DesktopSetup.running("PORT=5901\nPASSWORD=abcdEFGH\n")); assertEquals(0, DesktopSetup.running("PORT=\nPASSWORD=abcdEFGH\n")!!.port); assertNull(DesktopSetup.running(""))
    }
    /** They go into a command that runs as the administrator. */
    @Test fun onlyNamesOfPackagesPass() = assertEquals(listOf("libtk8.6", "g++-13"), DesktopCheck.names("libtk8.6 ; -rf \$(x) `y` --force g++-13 a|b"))
    @Test fun whatIsShownIsWhatRuns() {
        val (password, start) = DesktopSetup.shown(DesktopCheck.Screen(":7", "", "/home/me/.Xauthority"), null)
        assertTrue(password.substringBefore(" >") in scripts["start"]!!)
        for (flag in listOf("-localhost", "-no6", "-shared", "-timeout 30", "-bg")) assertTrue(" $flag" in start && " $flag" in scripts["start"]!!, flag)
    }
}
