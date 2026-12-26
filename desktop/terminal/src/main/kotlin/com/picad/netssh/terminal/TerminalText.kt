package com.picad.netssh.terminal

import java.awt.Desktop
import java.net.URI
import kotlin.concurrent.thread

// Text from outside (servers, the clipboard) made safe.

private const val MAX_TITLE = 100
private const val MAX_URL = 2048

/** A title set by a remote program: one line, no control or invisible characters (they can reverse or hide text), at most 100 characters. */
fun cleanTitle(s: String): String {
    val sb = StringBuilder()
    s.codePoints().limit(4096).forEach { c ->
        when (Character.getType(c).toByte()) {
            Character.CONTROL, Character.SPACE_SEPARATOR, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> if (sb.isNotEmpty() && sb.last() != ' ') sb.append(' ')
            Character.FORMAT, Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED -> {}
            else -> sb.appendCodePoint(c)
        }
    }
    val t = sb.toString().trim()
    if (t.codePointCount(0, t.length) <= MAX_TITLE) return t
    return t.substring(0, t.offsetByCodePoints(0, MAX_TITLE - 1)).trimEnd() + "…"
}

/** Clipboard text with control characters removed, except tab and new line. Without ESC it can't end a bracketed paste early or send commands to the program. */
fun cleanPaste(s: String) = s.replace("\r\n", "\n").replace('\r', '\n').filter { it == '\n' || it == '\t' || !it.isISOControl() }

/** A snippet as typed keys: Enter is a carriage return, and the last line is entered too. */
internal fun typed(s: String) = s.replace("\r\n", "\n").replace('\n', '\r').let { if (it.isEmpty() || it.endsWith('\r')) it else it + "\r" }

/** [s] if it is a full http or https address, else null. */
fun webUrl(s: String): String? = s.takeIf { it.length <= MAX_URL && it.none { c -> c.isWhitespace() || c.isISOControl() } }?.let {
    val u = runCatching { URI(it) }.getOrNull() ?: return null
    if (u.scheme?.lowercase() in setOf("http", "https") && !u.host.isNullOrEmpty()) u.toASCIIString() else null
}

internal class FoundUrl(val url: String, val range: IntRange)
private val urlPattern = Regex("""\bhttps?://[^\s<>"'`{}|\\^]+""", RegexOption.IGNORE_CASE)

/** The web address in [line] that covers position [at]. Punctuation after it isn't part of it, nor is a bracket that was opened before it. */
internal fun urlAt(line: String, at: Int): FoundUrl? {
    val m = urlPattern.findAll(line).firstOrNull { at in it.range } ?: return null
    var s = m.value
    while (s.isNotEmpty()) {
        val c = s.last()
        val open = when (c) { ')' -> '('; ']' -> '['; else -> null }
        if (c in ".,;:!?*" || open != null && s.count { it == c } > s.count { it == open }) s = s.dropLast(1) else break
    }
    val range = m.range.first until m.range.first + s.length
    return if (at in range) webUrl(s)?.let { FoundUrl(it, range) } else null
}

fun openInBrowser(url: String) {
    val u = webUrl(url) ?: return
    thread(isDaemon = true, name = "netssh-open-link") { runCatching { Desktop.getDesktop().browse(URI(u)) } }
}
