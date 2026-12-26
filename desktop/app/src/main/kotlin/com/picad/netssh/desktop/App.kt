package com.picad.netssh.desktop

import androidx.compose.runtime.*
import com.picad.netssh.*
import com.picad.netssh.terminal.TerminalView
import java.awt.CardLayout
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.util.concurrent.CompletableFuture
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.SwingUtilities

enum class Page(val title: String) { HOSTS("Hosts"), KEYS("Keychain"), SNIPPETS("Snippets"), FORWARDS("Port Forwarding"), KNOWN("Known Hosts"), SYNC("Sync"), SETTINGS("Settings") }
enum class Side(val title: String) { SNIPPETS("Snippets"), SFTP("SFTP"), FORWARDS("Forwards") }

/** One open connection. Connecting again keeps the tab and replaces what is in it. */
class Tab(val host: Host, side: Side) {
    val id = newId()
    var session by mutableStateOf(SshSession(host)); internal set
    var view by mutableStateOf(TerminalView(session, Vault.s.settings)); internal set
    var side by mutableStateOf(side)
    /** Kept here, so a transfer goes on while another tab or panel is shown. */
    var files by mutableStateOf<Files?>(null)
}

/** All terminals in one Swing panel: a hidden one keeps its size, so its shell isn't resized each time the tab changes. */
class Deck {
    private val cards = CardLayout()
    val panel = JPanel(cards)
    fun add(t: Tab) = panel.add(t.view.component, t.id)
    fun remove(v: TerminalView) { panel.remove(v.component); panel.revalidate(); panel.repaint() }
    fun show(t: Tab) = cards.show(panel, t.id)
}

/** A host key question that waits for the user. */
class KeyQuestion(val about: HostKeyQuestion) { val answer = CompletableFuture<Boolean>() }

/** What the window shows. Use it on the UI thread, which is Swing's event thread. */
open class App {
    var page by mutableStateOf(Page.HOSTS)
    val tabs = mutableStateListOf<Tab>()
    /** Null: the Vault tab. */
    var active by mutableStateOf<Tab?>(null); private set
    val deck = Deck()

    // Dialogs that can be opened from more than one place.
    var editing by mutableStateOf<Host?>(null)
    var installing by mutableStateOf<Pair<Host?, SshKey?>?>(null)
    var closing by mutableStateOf<Tab?>(null)
    var quitting by mutableStateOf(false)
    var problem by mutableStateOf<String?>(null)
    val questions = mutableStateListOf<KeyQuestion>()
    /** How many dialogs are open. */
    val overlays = mutableStateOf(0)
    /** Raised by Ctrl+F: the Hosts page puts the keyboard in its search field. */
    var findHosts by mutableStateOf(0)

    fun show(p: Page) { page = p; select(null) }

    fun select(t: Tab?) { active = t; if (t != null) { deck.show(t); t.view.focus() } }

    /** Opens a new tab for [host] and connects. */
    open fun connect(host: Host, side: Side = Side.SNIPPETS) { val t = Tab(host, side); wire(t); tabs += t; select(t) }

    /** Uses the host as it is saved now, so a corrected password or address counts. */
    fun reconnect(t: Tab) {
        val at = tabs.indexOf(t); if (at < 0) return
        val new = Tab(Vault.host(t.host.id) ?: t.host, t.side); wire(new); tabs[at] = new
        drop(t); if (active === t) select(new)
    }

    private fun wire(t: Tab) { deck.add(t); t.view.onWindowKey = { key(it) } }
    private fun drop(t: Tab) { t.files?.close(); deck.remove(t.view); t.view.dispose() }

    /** Asks first when the connection is still in use. */
    fun close(t: Tab) { if (busy(t)) closing = t else closeNow(t) }
    fun closeNow(t: Tab) {
        val at = tabs.indexOf(t); if (at < 0) return
        tabs.removeAt(at); if (active === t) select(tabs.getOrNull(at) ?: tabs.lastOrNull())
        drop(t)
    }
    fun busy(t: Tab) = t.session.status.value == SessionStatus.CONNECTED
    fun closeAll() = tabs.toList().forEach(::closeNow)

    private fun cycle(by: Int) { val all = listOf(null) + tabs; select(all[Math.floorMod(all.indexOf(active) + by, all.size)]) }

    /** The window's own shortcuts: Ctrl+Tab, Ctrl+Shift+Tab, Ctrl+W, Ctrl+T, and Ctrl+F for the hosts. False: not one of them. */
    fun key(code: Int, ctrl: Boolean, shift: Boolean): Boolean {
        if (!ctrl) return false
        when {
            code == KeyEvent.VK_TAB -> cycle(if (shift) -1 else 1)
            shift -> return false
            code == KeyEvent.VK_W -> close(active ?: return false)
            code == KeyEvent.VK_T -> { show(Page.HOSTS); findHosts++ }
            code == KeyEvent.VK_F && active == null && page == Page.HOSTS -> findHosts++
            else -> return false
        }
        return true
    }
    private fun key(k: KeyStroke) = key(k.keyCode, k.modifiers and InputEvent.CTRL_DOWN_MASK != 0, k.modifiers and InputEvent.SHIFT_DOWN_MASK != 0)

    /** Changes the vault or the secrets. False, with a message for the user, when that couldn't be written to the disk. */
    fun save(change: () -> Unit): Boolean = try { change(); true } catch (e: Exception) { problem = "Couldn't save the change. ${e.message ?: "Check that the disk isn't full."}"; false }

    /** Answers the SSH threads' questions about host keys with a dialog. */
    val hostKeys = HostKeyAsker { q ->
        val x = KeyQuestion(q)
        SwingUtilities.invokeLater { questions += x }
        try { x.answer.get() } catch (_: InterruptedException) { false } finally { SwingUtilities.invokeLater { questions -= x } }
    }

    /** The terminal follows the settings, also when sync changes them. */
    fun apply(s: Settings) = tabs.forEach { it.view.setTheme(themeNamed(s.theme)); it.view.setFontSize(s.fontSize); it.view.setBackspaceCtrlH(s.backspaceCtrlH) }
}

private val variable = Regex("""\{\{([A-Za-z0-9_]+)\}\}""")
/** Puts values into a snippet such as "restart {{SERVICE}}"; [Snippet.variables] has the names. */
fun fill(script: String, values: Map<String, String>): String = variable.replace(script) { values[it.groupValues[1]] ?: "" }

/** "user@host:port" and what the login uses, for the hosts list and the status bar. */
val Host.address get() = (if (username.isBlank()) "" else "$username@") + "${if (':' in hostname) "[$hostname]" else hostname}:$port"
/** ED25519, RSA or ECDSA, however the device that made the key wrote it. */
fun keyType(type: String) = when { type.contains("ed25519", true) -> "ED25519"; type.contains("rsa", true) -> "RSA"; type.contains("ec", true) -> "ECDSA"; else -> type }

/** "now", "2 min ago", "yesterday", and a date after a week. */
fun ago(time: Long, now: Long = System.currentTimeMillis(), zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): String {
    val min = (now - time) / 60_000
    fun day(t: Long) = java.time.Instant.ofEpochMilli(t).atZone(zone).toLocalDate()
    val days = java.time.temporal.ChronoUnit.DAYS.between(day(time), day(now))
    return when {
        min < 1 -> "now"; min < 60 -> "$min min ago"
        days < 1 -> if (min < 120) "1 hour ago" else "${min / 60} hours ago"
        days == 1L -> "yesterday"; days < 7 -> "$days days ago"
        else -> day(time).format(java.time.format.DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.MEDIUM))
    }
}
