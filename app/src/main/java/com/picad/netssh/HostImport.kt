package com.picad.netssh

// "Import hosts from a file": reads an SSH config file. No Android imports, so it can be tested without a phone.

/** What to tell after the import, and the hosts to add. */
data class ImportResult(val title: String, val message: String?, val new: List<Host> = emptyList())

/** [text]: null when the file can't be read. [have]: the hosts that are in the list already; those stay as they are. */
fun importHosts(text: String?, have: List<Host>): ImportResult {
    val found = readSshConfig(text ?: "")
    if (found.isEmpty()) return ImportResult("No hosts were found in this file", "Choose an SSH config file. On a computer it is usually ~/.ssh/config.")
    val new = found.filter { f -> have.none { it.label == f.label && it.hostname == f.hostname && it.port == f.port && it.username == f.username } }
    val old = found.size - new.size
    if (new.isEmpty()) return ImportResult("Nothing new to add", if (old == 1) "The host in this file is already in your list." else "All $old hosts in this file are already in your list.")
    return ImportResult("Added ${new.size} host${if (new.size == 1) "" else "s"}",
        when (old) { 0 -> null; 1 -> "1 was already in your list, so it was left as it is."; else -> "$old were already in your list, so they were left as they are." }, new)
}

internal fun readSshConfig(text: String): List<Host> {
    val out = mutableListOf<Host>(); var cur: Host? = null
    for (raw in text.lineSequence()) {
        val line = raw.trim()
        if (line.isEmpty() || line.startsWith("#")) continue
        // Keyword and value may be separated by spaces, tabs or "=", and the value may be in quotes.
        val at = line.indexOfAny(charArrayOf(' ', '\t', '=')); if (at < 0) continue
        val value = line.substring(at).trim(' ', '\t', '=', '"'); if (value.isEmpty()) continue
        when (line.take(at).lowercase()) {
            "host" -> {
                cur?.let { out += it }
                // "Host web www": the first name is the label. Patterns are rules for other hosts, not hosts.
                cur = value.split(Regex("\\s+")).firstOrNull { n -> n.none { it in "*?!" } }?.let { Host(label = it, hostname = it) }
            }
            "match" -> { cur?.let { out += it }; cur = null }   // a rule for some hosts, not a host
            "hostname" -> cur = cur?.copy(hostname = value)
            "user" -> cur = cur?.copy(username = value)
            "port" -> cur = cur?.copy(port = value.toIntOrNull()?.takeIf { it in 1..65535 } ?: 22)
        }
    }
    cur?.let { out += it }
    return out.filter { validHost(it.hostname) }
}
