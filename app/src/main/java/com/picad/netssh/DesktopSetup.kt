package com.picad.netssh

import net.schmizz.sshj.SSHClient

/**
 * Sets up, starts and undoes sharing the desktop that already runs on a Linux server. The same scripts as DesktopSetup.swift in the iPhone app; change both.
 * x11vnc runs only while a desktop is open: it stops when the last viewer leaves, or after 30 seconds when nobody comes. So there is no service.
 * Everything NET SSH makes is in ~/.netssh on the server: the password, the list of packages it added, and x11vnc's log.
 */
object DesktopSetup {
    private const val D = "$"
    /** ours: the x11vnc of this account that uses NET SSH's password, as "process port". Others are never touched, and another account can't pose as it. */
    private val COMMON = """
        umask 077; export LC_ALL=C; d="${D}HOME/.netssh"; f="${D}d/desktop-password"
        ours() {
          for c in ${D}(grep -lx x11vnc /proc/[0-9]*/comm 2>/dev/null); do
            [ -O "${D}{c%/comm}" ] || continue
            tr '\0' '\n' < "${D}{c%comm}cmdline" 2>/dev/null | awk -v f="${D}f" -v p="${D}{c#/proc/}" '${D}0 == f { mine = 1 } last == "-rfbport" { port = ${D}0 } { last = ${D}0 } END { if (mine) print int(p) " " port }'
          done | head -n 1
        }
    """.trimIndent()
    /** The password is made on the server and read from there, so it never stands in a command that other accounts can see. */
    private val START = """
        if [ -n "${D}make" ] && [ ! -s "${D}f" ]; then
          rm -f "${D}f"; mkdir -p "${D}d" && chmod 700 "${D}d" && tr -dc 'A-HJ-NP-Za-km-z2-9' < /dev/urandom | head -c 8 > "${D}f.${D}${D}"
          ln "${D}f.${D}${D}" "${D}f" 2>/dev/null; rm -f "${D}f.${D}${D}" # when two devices do this at once, the first one's password counts
        fi
        [ -s "${D}f" ] || exit 0
        o="${D}(ours)"
        if [ -z "${D}o" ] && [ -n "${D}screen" ]; then
          used=" ${D}(cat /proc/net/tcp /proc/net/tcp6 2>/dev/null | awk '${D}4 == "0A" { split(${D}2, a, ":"); printf "%s ", a[2] }')"
          for port in ${D}want 5901 5902 5903 5900; do
            case "${D}used" in *" ${D}(printf '%04X' "${D}port") "*) continue;; esac
            x11vnc -norc -display "${D}screen" ${D}{auth:+-auth "${D}auth"} -localhost -rfbport "${D}port" -rfbportv6 "${D}port" -no6 -passwdfile "${D}f" -shared -timeout 30 -bg -o "${D}d/desktop.log" </dev/null >/dev/null 2>&1
            break
          done
          o="${D}(ours)"; [ -n "${D}o" ] || { sleep 1; o="${D}(ours)"; }
        fi
        echo "PORT=${D}{o#* }"; echo "PASSWORD=${D}(head -c 8 "${D}f")"
        exit 0
    """.trimIndent()
    /**
     * admin <command> runs a command that may start with sudo. The server's password comes on the input, one line, and only when sudo wants one.
     * It goes on when the phone loses the connection, because half an installation is worse: so its output goes into a file. umask as usual, for what packages create.
     * busy is a link whose target is the number of the process that works here, so two devices don't install or undo at the same time.
     */
    private val ADMIN = """
        trap '' HUP PIPE
        mkdir -p "${D}d" && chmod 700 "${D}d"
        ln -s "${D}${D}" "${D}d/busy" 2>/dev/null || {
          o="${D}(readlink "${D}d/busy")"
          if grep -qa desktop-packages "/proc/${D}o/cmdline" 2>/dev/null || { rm -f "${D}d/busy"; ! ln -s "${D}${D}" "${D}d/busy" 2>/dev/null; }; then
            echo "NET SSH is still working on this server. Wait a minute, then check again."; echo "NETSSH=failed"; exit 0
          fi
        }
        trap 'rm -f "${D}d/busy" "${D}d/before" "${D}d/after" "${D}d/setup.log"; rmdir "${D}d" 2>/dev/null' EXIT
        run() { (umask 022; sh -c "${D}1") > "${D}d/setup.log" 2>&1; tail -n 20 "${D}d/setup.log"; }
        admin() {
          case "${D}1" in
            "sudo "*)
              echo "COMMAND=${D}1"
              if sudo -n true 2>/dev/null; then run "${D}1" </dev/null
              elif [ -z "${D}asked" ]; then echo "NETSSH=password"; exit 0
              else
                IFS= read -r p
                why="${D}(printf '%s\n' "${D}p" | sudo -S -v 2>&1 >/dev/null)" || {
                  case "${D}why" in
                    *sudoers*|*"not allowed"*|*"may not run"*|*"afraid I can"*) echo "NETSSH=denied";;
                    *orry*|*ncorrect*|*"ry again"*|*"uthentication fail"*) echo "NETSSH=wrong";;
                    *) echo "${D}why"; echo "NETSSH=failed";;
                  esac; exit 0; }
                printf '%s\n' "${D}p" | run "sudo -S ${D}{1#sudo }"
              fi;;
            *) run "${D}1" </dev/null;;
          esac
        }
        list() {
          if command -v dpkg-query >/dev/null 2>&1; then dpkg-query -W -f '${D}{db:Status-Abbrev} ${D}{Package}\n' | awk '${D}1 == "ii" { print ${D}2 }'
          elif command -v rpm >/dev/null 2>&1; then rpm -qa --qf '%{NAME}\n'
          elif command -v pacman >/dev/null 2>&1; then pacman -Qq; fi 2>/dev/null | sort -u
        }
        has() { case " ${D}1 " in *" ${D}2 "*) return 0;; esac; return 1; }
    """.trimIndent()
    /** What was added is written down before anything else, also when x11vnc itself failed, so Undo knows it. */
    private val INSTALL = """
        list > "${D}d/before"
        admin "${D}command"
        if [ -s "${D}d/before" ]; then
          { cat "${D}d/desktop-packages" 2>/dev/null; list | comm -13 "${D}d/before" -; } | sort -u > "${D}d/after"
          [ -s "${D}d/after" ] && mv "${D}d/after" "${D}d/desktop-packages"
        fi
        hash -r; command -v x11vnc >/dev/null 2>&1 || { echo "NETSSH=failed"; exit 0; }
        echo "SETUP=${D}(cat "${D}d/desktop-packages" 2>/dev/null | tr '\n' ' ')"; echo "NETSSH=ok"
    """.trimIndent()
    /**
     * Removes only what the setup added, and only when nothing else would go along: otherwise only x11vnc, or nothing. What the owner has chosen by hand since then stays too.
     * The password goes and sharing stops also when removing fails. SETUP says what stayed because something else needs it.
     */
    private val UNDO = """
        now=" ${D}(list | tr '\n' ' ') "; manual=" ${D}(apt-mark showmanual 2>/dev/null | tr '\n' ' ') "; p=""
        for n in ${D}packages; do
          has "${D}now" "${D}n" || continue
          [ "${D}n" != x11vnc ] && has "${D}manual" "${D}n" && continue
          p="${D}p ${D}n"
        done
        more() { apt-get -s remove "${D}@" 2>/dev/null | awk -v mine=" ${D}* " '${D}1 == "Remv" && !index(mine, " " ${D}2 " ") { more = 1 } END { exit !more }'; }
        if command -v apt-get >/dev/null 2>&1; then
          if [ -n "${D}p" ] && more ${D}p; then
            if has "${D}p" x11vnc && ! more x11vnc; then p=" x11vnc"; else p=""; fi
          fi
          [ -n "${D}p" ] && admin "${D}{sudo}env NEEDRESTART_MODE=l apt-get remove -y${D}p"
        elif has "${D}p" x11vnc; then
          p=x11vnc
          if command -v rpm >/dev/null 2>&1 && rpm -q --whatrequires x11vnc >/dev/null 2>&1; then p=""
          elif command -v dnf >/dev/null 2>&1; then admin "${D}{sudo}dnf remove -y x11vnc"
          elif command -v zypper >/dev/null 2>&1; then admin "${D}{sudo}zypper --non-interactive remove --clean-deps x11vnc"
          elif ! pacman -Rsp x11vnc >/dev/null 2>&1; then p=""
          else admin "${D}{sudo}pacman -Rs --noconfirm x11vnc"; fi
        else p=""; fi
        o="${D}(ours)"; [ -n "${D}o" ] && kill "${D}{o%% *}"
        rm -f "${D}f" "${D}d/desktop.log"
        now=" ${D}(list | tr '\n' ' ') "
        for n in ${D}p; do has "${D}now" "${D}n" && { echo "NETSSH=failed"; exit 0; }; done
        rm -f "${D}d/desktop-packages"
        has "${D}packages" x11vnc && has "${D}now" x11vnc && echo "SETUP=x11vnc"
        echo "NETSSH=ok"
    """.trimIndent()

    private fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"
    private fun script(values: List<Pair<String, String>>, vararg parts: String) = (values.map { "${it.first}=${quote(it.second)}" } + COMMON + parts).joinToString("\n")
    /** [screen] null: only looks whether it runs already. [make]: may set a password, which only the setup does. */
    fun startScript(screen: DesktopCheck.Screen?, port: Int?, make: Boolean) =
        script(listOf("screen" to (screen?.display ?: ""), "auth" to (screen?.authority ?: ""), "want" to (port?.toString() ?: ""), "make" to if (make) "1" else ""), START)
    fun installScript(command: String, asked: Boolean) = script(listOf("command" to command, "asked" to if (asked) "1" else ""), ADMIN, INSTALL)
    fun undoScript(packages: List<String>, root: Boolean, asked: Boolean) =
        script(listOf("packages" to packages.joinToString(" "), "sudo" to if (root) "" else "sudo ", "asked" to if (asked) "1" else ""), ADMIN, UNDO)
    /** What the setup runs to make the password and to start, for the user to read. The same as in the scripts above. */
    fun shown(s: DesktopCheck.Screen, port: Int?): Pair<String, String> {
        val p = port ?: 5901; val auth = if (s.authority.isEmpty()) "" else " -auth " + if (s.authority.all { it.isLetterOrDigit() || it in "/._-" }) s.authority else quote(s.authority)
        return "tr -dc 'A-HJ-NP-Za-km-z2-9' < /dev/urandom | head -c 8 > ~/.netssh/desktop-password" to
            "x11vnc -norc -display ${s.display}$auth -localhost -rfbport $p -rfbportv6 $p -no6 -passwdfile ~/.netssh/desktop-password -shared -timeout 30 -bg -o ~/.netssh/desktop.log"
    }

    // ---- Answers ----
    sealed interface Answer {
        data class Ok(val packages: List<String>) : Answer
        data object Password : Answer
        data object Wrong : Answer
        data object Denied : Answer
        /** [why]: the last lines of what the server said. */
        data class Failed(val why: String) : Answer
    }
    fun answer(text: String): Answer {
        val lines = text.lines().map { it.trim() }
        return when (lines.lastOrNull { it.startsWith("NETSSH=") }?.drop(7)) {
            "ok" -> Answer.Ok(DesktopCheck.names(lines.lastOrNull { it.startsWith("SETUP=") }?.drop(6).orEmpty()))
            "password" -> Answer.Password
            "wrong" -> Answer.Wrong
            "denied" -> Answer.Denied
            else -> Answer.Failed(lines.filter { it.isNotEmpty() && !it.startsWith("NETSSH=") }.takeLast(4).joinToString("\n"))
        }
    }
    /** The command that sudo is asked for, as the server chose it. */
    fun command(text: String) = text.lines().lastOrNull { it.startsWith("COMMAND=") }?.drop(8)?.trim()
    /** [port] 0: it is set up, but didn't start. [problem]: why, as the end of a sentence. */
    data class Running(val port: Int, val password: String, val problem: String? = null)
    /** Null: not set up. */
    fun running(text: String): Running? {
        fun of(k: String) = text.lineSequence().firstOrNull { it.startsWith(k) }?.drop(k.length).orEmpty()
        return of("PASSWORD=").ifEmpty { null }?.let { Running(of("PORT=").toIntOrNull() ?: 0, it) }
    }

    // ---- On the server ----
    /** [input] is sent once to the command, on its input: for the server's own password, which must not stand in a command. */
    fun run(c: SSHClient, script: String, input: String? = null, seconds: Long = 20): String = c.startSession().use { s ->
        var late = false
        val limit = later(seconds * 1000) { late = true; runCatching { s.close() } }
        try {
            val cmd = s.exec("sh -c " + quote(script))
            if (input != null) cmd.outputStream.run { write((input + "\n").toByteArray()); flush() }
            val out = java.io.ByteArrayOutputStream(); val b = ByteArray(8192)
            while (out.size() < 1 shl 20) { val n = cmd.inputStream.read(b); if (n < 0) break; out.write(b, 0, n) }
            if (late) throw SshError("The server didn't finish in time.")
            out.toString("UTF-8")
        } catch (e: java.io.IOException) { throw if (late) SshError("The server didn't finish in time.", e) else e } finally { limit.cancel(false) }
    }
    fun check(c: SSHClient) = DesktopCheck(run(c, DesktopCheck.SCRIPT))
    /** For a server that was set up before: starts sharing. Null when it wasn't. */
    fun start(c: SSHClient, port: Int?): Running? {
        val i = check(c); return if (i.isSetUp) running(run(c, startScript(i.screen, port, false)))?.copy(problem = i.problem) else null
    }
    /** NET SSH's own password, when its x11vnc is what listens on this port. */
    fun password(c: SSHClient, port: Int): String? = runCatching { running(run(c, startScript(null, null, false), seconds = 8)) }.getOrNull()?.takeIf { it.port == port }?.password
}
