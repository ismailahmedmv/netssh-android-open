package com.picad.netssh

// Reading the address of a server. One source for the Android and the Windows app, so no Android imports here.

/** What someone typed as an address. [user] is empty and [port] null when it has none. [problem]: it isn't an address, and why. */
data class Address(val user: String = "", val host: String = "", val port: Int? = null, val problem: String? = null)

/** Reads "user@host:port", "ssh://user@host:port/", "ssh user@host -p 2222" and IPv6 addresses, which need brackets when a port follows. */
fun parseAddress(text: String): Address {
    val bad = Address(problem = "Enter an address such as admin@203.0.113.10 or admin@example.com:2222.")
    val words = text.trim().split(Regex("\\s+")).toMutableList(); var port: String? = null
    if (words.size > 1 && words[0].equals("ssh", true)) words.removeAt(0)
    val p = words.indexOfFirst { it.startsWith("-p") }
    if (p >= 0) port = words.removeAt(p).drop(2).ifEmpty { if (p < words.size) words.removeAt(p) else "" }
    var host = words.singleOrNull() ?: return bad
    if (host.startsWith("ssh://", true)) host = host.drop(6).substringBefore('/')
    val user = host.substringBeforeLast('@', "").substringBefore(':'); host = host.substringAfterLast('@')   // "user:password@host" must not show a password in the list
    if (host.startsWith('[')) {
        val after = host.substringAfter(']', "?"); host = host.drop(1).substringBefore(']')
        if (after.startsWith(':')) port = port ?: after.drop(1) else if (after.isNotEmpty()) return bad
    } else if (host.count { it == ':' } == 1) { port = port ?: host.substringAfter(':'); host = host.substringBefore(':') }
    if (!validHost(host)) return bad
    val n = port?.toIntOrNull()?.takeIf { it in 1..65535 }
    return if (port != null && n == null) Address(problem = "The port must be a number from 1 to 65535.") else Address(user, host, n)
}

/** A name, an IPv4 address or an IPv6 address without brackets. */
fun validHost(h: String) = if (':' in h) h.count { it == ':' } > 1 && Regex("[0-9A-Fa-f:.]+(%[A-Za-z0-9._-]+)?").matches(h)
    else h.isNotEmpty() && h[0] != '-' && h.all { it.isLetterOrDigit() || it in ".-_" }

/** The saved host that [a] means. Without a username only when there is no doubt which one. */
fun List<Host>.at(a: Address): Host? {
    val same = filter { it.hostname.equals(a.host, true) && it.port == (a.port ?: 22) }
    return if (a.user.isEmpty()) same.singleOrNull()?.takeIf { it.username.isNotBlank() || it.identityId != null } else same.firstOrNull { it.username == a.user }
}
