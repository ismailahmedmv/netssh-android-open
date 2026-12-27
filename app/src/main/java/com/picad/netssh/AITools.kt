package com.picad.netssh

// Installs AI coding tools on a server: the list of tools, the shell scripts and what the server answers. No Android imports, so it can be tested without a phone.
// The same tools, versions and scripts as NETSSH/AITools.swift in the iPhone app; change both. Why it works this way is explained there. In short:
// each tool installs a set version into the home folder, never with sudo, and updates itself afterwards. The list is built in, because commands that
// run on people's servers should only change with an app update.

class AITool(
    val id: String,   // also the command on the server
    val name: String, val maker: String, val needs: String,
    private val method: Method,
    /** The version this app installs. Null: the maker's installer always takes the latest. */
    val version: String? = null,
    /** The same version on npm, for when the maker's script fails and the server has Node.js. */
    val npm: String? = null,
    val minNode: Int = 0, val minMemoryMB: Int = 0,
    /** Listed under "More". */
    val more: Boolean = false,
) {
    sealed interface Method {
        /** The maker's install script; [args] choose the version. */
        class Script(val url: String, val shell: String, val args: String = "") : Method
        class Npm(val pkg: String) : Method
        /** A Python tool, installed with uv. */
        class Uv(val pkg: String, val python: String, val uv: String) : Method
    }
    val needsBash get() = method is Method.Script && method.shell == "bash"
    val needsNode get() = method is Method.Npm

    /** What runs on the server, also shown to the user. */
    fun command(curl: Boolean): String {
        fun fetch(url: String) = if (curl) "curl -fsSL $url" else "wget -qO- $url"
        return when (method) {
            is Method.Script -> fetch(method.url) + " | " + method.shell + if (method.args.isEmpty()) "" else " -s -- " + method.args
            is Method.Npm -> npmInstall(method.pkg)
            is Method.Uv -> "command -v uv >/dev/null 2>&1 || " + fetch("https://astral.sh/uv/${method.uv}/install.sh") +
                " | env UV_NO_MODIFY_PATH=1 sh; uv tool install --force --python ${method.python} --with pip ${method.pkg}"
        }
    }

    /** True when the server's version is older than the one this app installs. A tool that updated itself is never put back. */
    fun isNewerThan(installed: String): Boolean {
        val mine = version?.let(::numbers) ?: return false; val theirs = numbers(installed) ?: return false
        for (i in 0 until maxOf(mine.size, theirs.size)) { val a = mine.getOrElse(i) { 0 }; val b = theirs.getOrElse(i) { 0 }; if (a != b) return a > b }
        return false
    }
    private fun numbers(text: String) = Regex("\\d+(\\.\\d+)+").find(text)?.value?.split('.')?.mapNotNull { it.toIntOrNull() }

    companion object {
        internal fun npmInstall(pkg: String) = "npm install -g --prefix \"\$HOME/.npm-global\" $pkg"

        val all = listOf(
            AITool("claude", "Claude Code", "Anthropic", "Needs a Claude Pro or Max plan, or an API key",
                Method.Script("https://claude.ai/install.sh", "bash", "2.1.352"), "2.1.352", "@anthropic-ai/claude-code@2.1.352", minMemoryMB = 3500),
            AITool("codex", "Codex CLI", "OpenAI", "Needs a ChatGPT plan or an API key",
                Method.Script("https://chatgpt.com/codex/install.sh", "sh", "--release 0.180.0"), "0.180.0", "@openai/codex@0.180.0"),
            AITool("agy", "Antigravity CLI", "Google", "Needs a Google account", Method.Script("https://antigravity.google/install.sh", "bash")),
            AITool("opencode", "OpenCode", "Open source", "Works with many AI providers",
                Method.Script("https://opencode.ai/v2/install", "bash", "--version 1.19.6"), "1.19.6", "opencode-ai@1.19.6"),
            AITool("aider", "Aider", "Open source", "Needs your own API key", Method.Uv("aider-chat==0.86.2", "python3.12", "0.14.0"), "0.86.2"),
            AITool("gemini", "Gemini CLI", "Google", "Older tool. Needs Node.js 20 or newer", Method.Npm("@google/gemini-cli@0.74.1"), "0.74.1", minNode = 20, more = true),
        )
    }
}

object AIShell {
    /** Where the installers put things, so the checks find a tool that the login shell doesn't know yet. */
    private const val PATHS = "export PATH=\"\$HOME/.local/bin:\$HOME/.opencode/bin:\$HOME/.codex/bin:\$HOME/.npm-global/bin:\$PATH\""

    /** Run by sh, whatever the user's login shell is. */
    fun wrap(script: String) = "sh -c '" + script.replace("'", "'\\''") + "'"

    val check = $$"""
        $$PATHS
        echo "OS=$(uname -s)"
        echo "ARCH=$(uname -m)"
        if [ -r /etc/os-release ]; then . /etc/os-release; echo "DISTRO=$PRETTY_NAME"; elif [ "$(uname -s)" = Darwin ]; then echo "DISTRO=macOS $(sw_vers -productVersion 2>/dev/null)"; fi
        if [ -r /proc/meminfo ]; then echo "MEM=$(awk '/MemTotal/{print int($2/1024)}' /proc/meminfo)"; else echo "MEM=$(( $(sysctl -n hw.memsize 2>/dev/null || echo 0) / 1048576 ))"; fi
        command -v curl >/dev/null 2>&1 && echo CURL=1
        command -v wget >/dev/null 2>&1 && echo WGET=1
        command -v bash >/dev/null 2>&1 && echo BASH=1
        command -v node >/dev/null 2>&1 && echo "NODE=$(node -v 2>/dev/null)"
        T=""; command -v timeout >/dev/null 2>&1 && T="timeout 15"
        for t in $${AITool.all.joinToString(" ") { it.id }}; do
          if command -v "$t" >/dev/null 2>&1; then v=$($T "$t" --version 2>/dev/null </dev/null | head -n 1); echo "HAVE_$t=${v:-installed}"; fi
        done
        exit 0
    """.trimIndent()

    fun install(t: AITool, curl: Boolean): String {
        // The maker's script left no command behind: the same version from npm, if the server has npm.
        val npm = t.npm?.let { "if ! command -v ${t.id} >/dev/null 2>&1 && command -v npm >/dev/null 2>&1; then " +
            "echo 'The install script did not work. Installing the same version from npm.'; ${AITool.npmInstall(it)} 2>&1; fi" } ?: ""
        return $$"""
            $$PATHS
            cd "$HOME"
            { $${t.command(curl)}; } 2>&1
            echo "NETSSH_RC=$?"
            $$npm
            T=""; command -v timeout >/dev/null 2>&1 && T="timeout 20"
            v=$($T $${t.id} --version 2>/dev/null </dev/null | head -n 1)
            echo "NETSSH_VERSION=$v"
            p=$(command -v $${t.id} 2>/dev/null)
            if [ -n "$p" ]; then
              d=$(dirname "$p")
              case "$d" in
                "$HOME"/*)
                  rel="${d#$HOME}"
                  # Add the folder to PATH in the start-up file of the user's own login shell, unless it is already there.
                  case "$(basename "${SHELL:-sh}")" in
                    bash) files=".bashrc .profile .bash_profile .bash_login"; rc=".bashrc"; line='export PATH="$HOME%s:$PATH"' ;;
                    zsh) files=".zshrc .zprofile .zshenv"; rc=".zshrc"; line='export PATH="$HOME%s:$PATH"' ;;
                    fish) files=".config/fish/config.fish"; rc=".config/fish/config.fish"; line='set -gx PATH $HOME%s $PATH'; mkdir -p "$HOME/.config/fish" ;;
                    *) files=".profile"; rc=".profile"; line='export PATH="$HOME%s:$PATH"' ;;
                  esac
                  found=""
                  for f in $files; do grep -qsF "$rel" "$HOME/$f" && found=1; done
                  if [ -z "$found" ]; then
                    printf "\n# Added by NET SSH (AI tools)\n$line\n" "$rel" >> "$HOME/$rc"
                    echo "NETSSH_PATH_ADDED=~$rel|~/$rc"
                  fi;;
              esac
            fi
            exit 0
        """.trimIndent()
    }
}

/** What [AIShell.check] found on a server. */
class AIServer(text: String) {
    private val found = text.lineSequence().filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=').trim() }
    private fun of(k: String) = found[k].orEmpty()
    val os = of("OS"); private val memoryMB = of("MEM").toIntOrNull() ?: 0; private val node = of("NODE")
    val curl = "CURL" in found; private val wget = "WGET" in found; private val bash = "BASH" in found
    /** Tool id -> its version. */
    val installed = found.filterKeys { it.startsWith("HAVE_") }.mapKeys { it.key.removePrefix("HAVE_") }

    val supported get() = os == "Linux" || os == "Darwin"
    /** "Ubuntu 24.04 · x86_64 · 8 GB RAM · curl found" */
    val summary get() = listOf(of("DISTRO").ifEmpty { os }, of("ARCH"),
        if (memoryMB >= 1024) "${(memoryMB + 512) / 1024} GB RAM" else if (memoryMB > 0) "$memoryMB MB RAM" else "",
        if (curl) "curl found" else if (wget) "wget found" else "no curl or wget").filter { it.isNotEmpty() }.joinToString(" · ")

    /** Why [t] can't be installed here; null when it can. */
    fun blocker(t: AITool): String? = when {
        t.needsNode -> { val major = node.dropWhile { !it.isDigit() }.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
            if (major >= t.minNode) null else "Needs Node.js ${t.minNode} or newer (${if (node.isEmpty()) "not found" else "found $node"})" }
        !curl && !wget -> "Needs curl or wget on the server"
        t.needsBash && !bash -> "Needs bash on the server (for example: apk add bash)"
        else -> null
    }
    fun canInstall(t: AITool) = blocker(t) == null && installed[t.id].let { it == null || t.isNewerThan(it) }
    fun warning(t: AITool) = if (memoryMB in 1 until t.minMemoryMB) "This server has $memoryMB MB RAM; ${t.name} asks for 4 GB" else null
}

/** Reads what an install prints: lines for the user, and the NETSSH_ lines that say how it went. */
class AIOutput(private val show: (String) -> Unit) {
    private val marks = mutableMapOf<String, String>(); private val part = StringBuilder()
    /** Empty when the tool doesn't run. */
    val version get() = marks["NETSSH_VERSION"].orEmpty().trim()
    /** The folder that was added to PATH and the file it was added to, or null. */
    val pathAdded get() = marks["NETSSH_PATH_ADDED"]?.split('|')?.takeIf { it.size == 2 }?.let { it[0] to it[1] }

    fun feed(text: String) { for (c in text) if (c == '\n') line() else part.append(c) }
    fun end() { if (part.isNotEmpty()) line() }
    private fun line() {
        // A progress bar draws over itself with "\r"; only its last state counts.
        val s = part.replace(ANSI, "").trimEnd('\r').substringAfterLast('\r'); part.setLength(0)
        if (s.startsWith("NETSSH_") && '=' in s) marks[s.substringBefore('=')] = s.substringAfter('=') else if (s.isNotBlank()) show(s)
    }
    private companion object { val ANSI = Regex("\u001b\\[[0-9;?]*[ -/]*[@-~]|\u001b\\][^\u0007\u001b]*(\u0007|\u001b\\\\)|\u001b[()][0-9A-Za-z]|\u001b[=>]") }
}
