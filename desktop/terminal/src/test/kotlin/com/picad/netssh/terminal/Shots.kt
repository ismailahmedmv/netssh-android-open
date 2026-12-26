package com.picad.netssh.terminal

import com.picad.netssh.themeNamed
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.awt.Robot
import java.io.File
import java.awt.event.KeyEvent.VK_F
import javax.imageio.ImageIO

/** Saves pictures of the view, to look at: NETSSH_SHOTS=/tmp/win-terminal-shots xvfb-run -a gradle :terminal:test --rerun --tests '*Shots' */
class Shots {
    private val sample = buildString {
        val e = "\u001b["
        append("Welcome to Ubuntu 24.04 LTS\r\n\r\n${e}1;32meditor@web$e" + "0m:${e}1;34m~/site$e" + "0m\$ ls -la --color\r\n")
        append("drwxr-xr-x  5 editor editor 4096 Dec 20 09:14 ${e}1;34massets$e" + "0m\r\n-rwxr-xr-x  1 editor editor  812 Dec 18 17:02 ${e}1;32mdeploy.sh$e" + "0m\r\n")
        append("lrwxrwxrwx  1 editor editor   11 Dec 18 17:02 ${e}1;36mlatest$e" + "0m -> ${e}1;34mreleases/42$e" + "0m\r\n-rw-r--r--  1 editor editor 9.1M Dec 11 08:40 ${e}1;31mbackup.tar.gz$e" + "0m\r\ndrwxrwxrwt  2 editor editor 4096 Dec 11 08:40 ${e}30;42mshared$e" + "0m ${e}37;41msetuid$e" + "0m\r\n\r\n")
        for (base in listOf(30, 90)) { for (i in 0..7) append("$e${base + i}m color${i} "); append("${e}0m\r\n") }
        for (base in listOf(40, 100)) { for (i in 0..7) append("$e${base + i};${if (i in 1..6) 97 else if (i == 0) 37 else 30}m color${i} "); append("${e}0m\r\n") }
        append("${e}1mbold$e" + "0m ${e}2mdim$e" + "0m ${e}3mitalic$e" + "0m ${e}4munderline$e" + "0m ${e}7minverse$e" + "0m ${e}38;5;208m256$e" + "0m ${e}38;2;255;105;180mtruecolor$e" + "0m\r\n\r\n")
        append("┌──────────┬──────────┐  ╔════════╗  ╭───────╮  ▁▂▃▄▅▆▇█ ░▒▓\r\n│ CPU  12% │ ████▌    │  ║ double ║  │ round │  ●○◆ ✓✗ → ⇒\r\n├──────────┼──────────┤  ╚════════╝  ╰───────╯\r\n│ RAM  61% │ ███████▏ │\r\n└──────────┴──────────┘\r\n")
        append("漢字かな交じり文 | 한국어 | ދިވެހި | é ñ ü | 😀 🚀 ✅ |\r\nabcdefghijklmnop | abcdef | (every | lines up)\r\n\r\n")
        append("See https://editorahmedmv.github.io/netssh/ for help.\r\n${e}1;32meditor@web$e" + "0m:${e}1;34m~/site$e" + "0m\$ ")
    }

    @Test fun save() {
        val dir = System.getenv("NETSSH_SHOTS"); assumeTrue(dir != null); needsDisplay()
        File(dir!!).mkdirs()
        for (name in listOf("Default", "Dracula", "Light")) Shown(900, 620, make = { TerminalView(it, themeNamed(name), 14) }).use { s ->
            fun shot(what: String) { Thread.sleep(400); val r = edt { s.frame.bounds }; ImageIO.write(Robot().createScreenCapture(r), "png", File(dir, "$name-$what.png")) }
            s.link.feed((1..60).joinToString("") { "old line $it\r\n" } + sample); waitFor("text") { "for help" in s.text }
            s.view.focus(); shot("text")
            s.press(VK_F, CTRL_SHIFT, '\u0006')
            edt { s.view.widget.findBar!!.components.filterIsInstance<javax.swing.JTextField>().first().text = "editor" }
            edt { s.view.panel.menu().show(s.view.panel, 420, 200) }; shot("menu-find")
        }
    }
}
