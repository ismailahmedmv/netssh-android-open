package com.picad.netssh

/** What a server has for a remote desktop. Phase 2 in docs/remote-desktop-vnc.md. The same script and rules as DesktopCheck.swift in the iPhone app, where the reasons are; change both. */
class DesktopCheck(text: String) {
    data class Screen(val display: String, val desktop: String = "", val authority: String = "")
    sealed interface Result {
        /** A VNC server already listens on the server itself. [open]: also on its other addresses. */
        data class Shared(val port: Int, val open: Boolean) : Result
        /** x11vnc is there and only has to be started. */
        data class Ready(val screen: Screen) : Result
        /** x11vnc has to be installed first. [command]: null when NET SSH doesn't know this system's way. [admin]: the account may probably do it. */
        data class Install(val screen: Screen, val command: String?, val admin: Boolean) : Result
        /** A Mac whose Screen Sharing is off. */
        data object MacOff : Result
        /** The desktop uses Wayland, which x11vnc can't share. */
        data object Wayland : Result
        data object NoDesktop : Result
        data object NotSupported : Result
    }

    val os: String
    val system: String
    val result: Result
    /** There is sudo, so an account outside the usual groups may still be allowed to install. Only trying tells. */
    val hasSudo: Boolean
    /** NET SSH has set it up before, or began to, and the packages that were added then. */
    val isSetUp: Boolean
    val packages: List<String>
    val screen: Screen?
    val isRoot: Boolean

    init {
        var os = ""; var system = ""; var packages = ""; var setUp: String? = null
        var admin = false; var sudo = false; var root = false; var x11vnc = false; var wayland = false
        val screens = LinkedHashMap<String, Screen>(); val ports = HashMap<Int, Boolean>()
        for (raw in text.lineSequence()) {
            val eq = raw.indexOf('='); if (eq < 0) continue
            val v = raw.substring(eq + 1).trim()
            when (raw.substring(0, eq)) {
                "OS" -> os = v
                "DISTRO" -> system = v
                "ROOT" -> root = v == "0"
                "ADMIN" -> admin = true
                "SUDO" -> sudo = true
                "X11VNC" -> x11vnc = true
                "PACKAGES" -> packages = v
                "SETUP" -> setUp = v
                "SCREEN" -> {
                    val p = v.split('|'); if (p.size != 4) continue
                    if (p[1] == "wayland") { wayland = true; continue }
                    // It goes into a command later, so nothing else than a screen's number.
                    if (!Regex(":[0-9]{1,5}").matches(p[0])) continue
                    val s = screens[p[0]] ?: Screen(p[0])
                    screens[p[0]] = s.copy(desktop = s.desktop.ifEmpty { p[2] }, authority = s.authority.ifEmpty { p[3] })
                }
                "LISTEN" -> { val p = v.split('|'); p[0].toIntOrNull(16)?.let { if (p.size == 2) ports[it] = ports[it] == true || p[1].uppercase() !in LOOPBACK } }
                // macOS: "127.0.0.1.5900", "::1.5900" or "*.5900".
                "LISTENS" -> { val dot = v.indexOfLast { it == '.' || it == ':' }; if (dot >= 0) v.substring(dot + 1).toIntOrNull()?.let { ports[it] = ports[it] == true || v.substring(0, dot) !in setOf("127.0.0.1", "::1", "localhost") } }
            }
        }
        this.os = os; this.system = system
        val port = listOf(5901, 5900, 5902, 5903).firstOrNull { it in ports }   // the order in which the app tries them
        // A program can be told about a screen without being part of a desktop, so one with a desktop's name goes first.
        val screen = screens.values.firstOrNull { it.desktop.isNotEmpty() } ?: screens.values.firstOrNull().takeIf { !wayland }
        this.screen = screen; isRoot = root; hasSudo = sudo; isSetUp = setUp != null; this.packages = names(setUp.orEmpty())
        result = when {
            port != null -> Result.Shared(port, ports[port] == true)
            os == "Darwin" -> Result.MacOff
            os != "Linux" -> Result.NotSupported
            screen == null -> if (wayland) Result.Wayland else Result.NoDesktop
            x11vnc -> Result.Ready(screen)
            else -> Result.Install(screen, command(packages, root), root || admin)
        }
    }

    /** For a server that was set up: why its desktop isn't shared, as the end of a sentence. */
    val problem get() = when (result) {
        is Result.Install -> "x11vnc is no longer installed."
        Result.Wayland -> "the desktop that is running uses Wayland, which x11vnc can't share."
        Result.NoDesktop -> "nobody is signed in to a desktop there now."
        else -> "x11vnc didn't start. Its messages are in ~/.netssh/desktop.log on the server."
    }

    companion object {
        private const val D = "$"
        val SCRIPT = """
    echo "OS=${D}(uname -s)"
    if [ -r /etc/os-release ]; then (. /etc/os-release; echo "DISTRO=${D}PRETTY_NAME"); fi
    id="${D}(id -u)"; echo "ROOT=${D}id"
    case " ${D}(id -nG 2>/dev/null) " in *" sudo "*|*" wheel "*|*" admin "*) command -v sudo >/dev/null 2>&1 && echo ADMIN=1;; esac
    command -v sudo >/dev/null 2>&1 && echo SUDO=1
    for p in apt-get dnf zypper pacman apk; do command -v ${D}p >/dev/null 2>&1 && { echo "PACKAGES=${D}p"; break; }; done
    command -v x11vnc >/dev/null 2>&1 && echo X11VNC=1
    [ -s "${D}HOME/.netssh/desktop-password" ] || [ -s "${D}HOME/.netssh/desktop-packages" ] && echo "SETUP=${D}(cat "${D}HOME/.netssh/desktop-packages" 2>/dev/null | tr '\n' ' ')"
    n=0
    for f in ${D}(grep -la 'DISPLAY=' /proc/[0-9]*/environ 2>/dev/null); do
      [ -r "${D}f" ] || continue
      n=${D}((n + 1)); [ ${D}n -gt 300 ] && break
      tr '\0' '\n' < "${D}f" 2>/dev/null | awk -F= '
        { k = ${D}1; v = substr(${D}0, length(k) + 2); gsub(/\|/, "", v) }
        k == "DISPLAY" { d = v } k == "XAUTHORITY" { a = v } k == "XDG_CURRENT_DESKTOP" { n = v } k == "XDG_SESSION_TYPE" { t = v } k == "WAYLAND_DISPLAY" && v != "" { w = 1 }
        END { sub(/\.[0-9]+${D}/, "", d); if (w || d ~ /^:[0-9]+${D}/) print "SCREEN=" d "|" (w || t == "wayland" ? "wayland" : "x11") "|" n "|" a }'
    done | sort -u | while IFS= read -r l; do
      x=${D}{l#SCREEN=:}; x=${D}{x%%|*}
      case "${D}l" in *"|wayland|"*) echo "${D}l";; *) [ -S "/tmp/.X11-unix/X${D}x" ] && echo "${D}l";; esac
    done
    if [ -r /proc/net/tcp ]; then
      cat /proc/net/tcp /proc/net/tcp6 2>/dev/null | awk '${D}4 == "0A" { n = split(${D}2, a, ":"); if (a[2] ~ /^170[CDEF]${D}/) print "LISTEN=" a[2] "|" a[1] }' | sort -u
    else
      netstat -an -p tcp 2>/dev/null | awk '${D}NF == "LISTEN" && ${D}4 ~ /[.:]590[0-3]${D}/ { print "LISTENS=" ${D}4 }' | sort -u
    fi
    exit 0
""".trimIndent()

        /** Names of packages. They go into a command that runs as the administrator, so nothing else passes. */
        fun names(s: String) = s.split(' ').filter { Regex("[A-Za-z0-9][A-Za-z0-9+._-]*").matches(it) }
        private fun command(packages: String, root: Boolean): String? {
            val c = when (packages) {
                "apt-get" -> "env NEEDRESTART_MODE=l apt-get install --no-remove -y x11vnc"   // without it Ubuntu restarts services, maybe the desktop too
                "dnf" -> "dnf install -y x11vnc"
                "zypper" -> "zypper --non-interactive install x11vnc"
                "pacman" -> "pacman -S --noconfirm x11vnc"
                else -> return null
            }
            return if (root) c else "sudo $c"
        }
        /** As /proc/net/tcp and tcp6 write it: groups of four bytes, each group backwards on most machines. */
        private val LOOPBACK = setOf("0100007F", "7F000001", "00000000000000000000000001000000", "00000000000000000000000000000001", "0000000000000000FFFF00000100007F", "00000000000000000000FFFF7F000001")
    }
}
