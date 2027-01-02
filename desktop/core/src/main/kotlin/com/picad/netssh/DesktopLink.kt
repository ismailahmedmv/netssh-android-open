package com.picad.netssh

/** The desktop of [host], through an SSH connection of its own that signs in as a terminal does. [first]: the port to try first when the host names none. */
fun desktopSession(host: Host, screen: DesktopSession.Screen, jpeg: (ByteArray, Int, Int) -> IntArray?, first: Int?, ask: (DesktopAsk) -> RfbLogin): DesktopSession {
    val link = SshLink(host)
    return DesktopSession(host.desktopPortNumber, link, { link.connect() }, ask, screen, jpeg, first)
}

/** Whether the desktop of [host] answers on the internet without SSH. Takes a few seconds. Behind a jump host there is nothing to reach from here. */
fun desktopIsExposed(host: Host) = host.jumpHostId.isNullOrBlank() && desktopIsExposed(host.hostname, host.desktopPortNumber?.let(::listOf) ?: DESKTOP_PORTS)
