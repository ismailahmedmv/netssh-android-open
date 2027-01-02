package com.picad.netssh

// Remote desktop over SSH: the connection around the VNC client (Rfb.kt), and the arithmetic of zooming and pointing.
// One source for the Android and the Windows app, so no Android imports here.
// The rule: VNC only ever runs inside the SSH connection, to a port on the server itself. No port is opened, here or there.

import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.ConnectionException
import net.schmizz.sshj.connection.channel.OpenFailException
import net.schmizz.sshj.connection.channel.direct.DirectConnection
import java.io.Closeable
import java.io.FilterInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.hypot

/** Screen 1 of a Linux VNC server, and the port of a Mac. Tried in this order when the host doesn't say. */
internal val DESKTOP_PORTS = listOf(5901, 5900)

/** Who asks for a login: the port, and whether it wants an account on a Mac ([wantsUser]) or a VNC server's password. [refused]: it didn't take the last one. */
class DesktopAsk(val port: Int, val wantsUser: Boolean, val refused: Boolean)

/** A login and what took it. It is only given to the same port and the same kind of sign-in again: on a shared server anyone can listen on a free port. */
class DesktopLogin(val port: Int, val wantsUser: Boolean, val login: RfbLogin) {
    fun fits(a: DesktopAsk) = port == a.port && wantsUser == a.wantsUser
    /** As it is saved, the same as on the iPhone. */
    val text get() = "$port\n${if (wantsUser) "mac" else "vnc"}\n${login.user}\n${login.password}"
    companion object {
        fun of(text: String?): DesktopLogin? {
            val l = text?.split("\n", limit = 4)?.takeIf { it.size == 4 && (it[1] == "mac" || it[1] == "vnc") } ?: return null
            return DesktopLogin(l[0].toIntOrNull() ?: return null, l[1] == "mac", RfbLogin(l[2], l[3]))
        }
    }
}

/**
 * One desktop. [connect] signs in to the server and is only called once; closing [link] must make it stop. [port]: null looks for it, at [first] first.
 * [ask] waits for the user when it has to.
 */
class DesktopSession(
    private val port: Int?, private val link: Closeable, private val connect: () -> SSHClient,
    private val ask: (DesktopAsk) -> RfbLogin, private val screen: Screen, private val jpeg: (ByteArray, Int, Int) -> IntArray?, private val first: Int? = null,
) : Closeable {
    /** Called on background threads. */
    interface Screen : RfbEvents {
        override fun login(wantsUser: Boolean): RfbLogin = throw IllegalStateException()   // the session asks
        /** It is over. [problem]: a sentence for the user, or null after [close]. */
        fun ended(problem: String?)
        /** How long the server takes to answer. */
        fun delay(ms: Int) {}
    }

    @Volatile private var rfb: RfbClient? = null
    @Volatile private var closed = false
    private var wanted = false
    private var wantedQuality = RfbQuality.AUTO
    private var wantedPictures = true
    @Volatile private var lastData = 0L
    @Volatile private var silent = false
    /** No desktop answers on this server at all. For after the end. */
    @Volatile var nothing = false; private set
    /** What NET SSH's own setup started on the server. Set once it is known. */
    @Volatile var own: DesktopSetup.Running? = null; private set

    /** The connection to send input to. Null until the desktop shows. */
    val client: RfbClient? get() = rfb

    /** False: view only. Can be set before the desktop shows. */
    var control: Boolean
        get() = synchronized(this) { wanted }
        set(on) = synchronized(this) { wanted = on; rfb?.control = on }
    var quality: RfbQuality
        get() = synchronized(this) { wantedQuality }
        set(q) = synchronized(this) { wantedQuality = q; rfb?.quality = q }

    /** False while nobody can see the desktop. */
    var watching: Boolean
        get() = synchronized(this) { wantedPictures }
        set(on) = synchronized(this) { wantedPictures = on; rfb?.watching = on }

    fun start() { thread(name = "desktop", isDaemon = true) {
        val problem = try { run(); null } catch (e: Throwable) { if (closed) null else if (silent) "The server stopped answering." else friendlySshError(e) }
        runCatching { link.close() }
        screen.ended(problem)
    } }

    private fun run() {
        val c = connect(); if (closed) return
        c.connection.timeoutMs = 10_000   // this connection is only for the desktop
        val clock = thread(name = "desktop-delay", isDaemon = true) { runCatching { while (true) { measure(c); Thread.sleep(5_000) } } }
        try {
            var other: SshError? = null
            val ports = ArrayDeque(port?.let(::listOf) ?: (listOfNotNull(first) + DESKTOP_PORTS).distinct()); var starts = 0
            while (true) {
                val p = ports.removeFirstOrNull() ?: own(c, starts++)?.port ?: break
                var refused = false
                while (true) {
                    if (closed) return
                    try { (open(c, p) ?: break).use { show(c, it, p, refused) } } catch (e: RfbPasswordRefused) { refused = true; late = null }
                    catch (e: DesktopForbidden) { other = other ?: e; break }
                    catch (e: RfbNotVnc) { other = other ?: e; break }   // something else has this port
                    catch (e: SshError) { if (late == null || e is SignInCancelled) throw e }   // the desktop didn't wait for the password, so call it again
                }
            }
            nothing = other == null
            throw other ?: SshError("No desktop is shared on this server." + if (port != null) " Nothing answers on its port $port." else "")
        } finally { clock.interrupt() }
    }

    /** Starts sharing on a server that NET SSH was set up on. Twice, because x11vnc may just be stopping after the last viewer left. */
    private fun own(c: SSHClient, starts: Int): DesktopSetup.Running? {
        if (starts > 1 || closed) return null
        if (starts > 0) Thread.sleep(1_000)
        own = runCatching { DesktopSetup.start(c, port) }.getOrNull() ?: return null
        if (own?.port == 0) { nothing = true; throw SshError("NET SSH was set up here to share the desktop, but ${own?.problem ?: "x11vnc didn't start."}") }
        return own
    }

    /** An answer that took so long that the desktop may have hung up before it came. */
    private var late: DesktopLogin? = null

    private fun show(c: SSHClient, ch: DirectConnection, port: Int, refused: Boolean) {
        val again = late; late = null
        val events = object : RfbEvents by screen {
            override fun login(wantsUser: Boolean): RfbLogin {
                // The password that NET SSH made is on the server, readable only for this account.
                if (!wantsUser && !refused && exact) {
                    if (own?.port != port) DesktopSetup.password(c, port)?.let { own = DesktopSetup.Running(port, it) }
                    own?.takeIf { it.port == port }?.let { return RfbLogin("", it.password) }
                }
                val t = System.nanoTime(); val who = DesktopAsk(port, wantsUser, refused)
                return again?.takeIf { it.fits(who) }?.login ?: ask(who).also { if (System.nanoTime() - t > 5_000_000_000) late = DesktopLogin(port, wantsUser, it) }
            }
            override fun opened(screen: RfbScreen, name: String) { late = null; this@DesktopSession.screen.opened(screen, name) }
        }
        val input = object : FilterInputStream(ch.inputStream) { override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, len).also { lastData = System.nanoTime() } }
        val r = RfbClient(input, ch.outputStream, events, jpeg)
        synchronized(this) { r.control = wanted; r.quality = wantedQuality; r.watching = wantedPictures; rfb = r }
        if (closed) r.close()
        try { r.run() } finally { synchronized(this) { rfb = null } }
    }

    /** The open line goes to 127.0.0.1, so NET SSH's own password may go there. */
    @Volatile private var exact = false
    /** 127.0.0.1 first: NET SSH's own x11vnc listens only there, and another account could have the same port on the server's IPv6 address. Null: nothing answers there. */
    private fun open(c: SSHClient, port: Int): DirectConnection? {
        var forbidden: DesktopForbidden? = null
        for (address in listOf("127.0.0.1", "localhost")) {
            exact = address == "127.0.0.1"
            try { return open(c, address, port) ?: continue } catch (e: DesktopForbidden) { forbidden = e }   // it may allow one of the two names
        }
        forbidden?.let { throw it }
        return null
    }
    private fun open(c: SSHClient, address: String, port: Int): DirectConnection? = try { c.newDirectConnection(address, port) } catch (e: OpenFailException) {
        // A server can allow single ports, so the next one is tried first.
        if (e.reason == OpenFailException.Reason.ADMINISTRATIVELY_PROHIBITED) throw DesktopForbidden("This server doesn't allow connections through SSH, which the desktop needs. Its setting is AllowTcpForwarding.", e)
        null
    } catch (e: ConnectionException) { if (c.isConnected && generateSequence<Throwable>(e) { it.cause }.any { it is TimeoutException }) null else throw e }

    /** Asks the server for a sign of life. Without one, and without pictures, it is gone. */
    private fun measure(c: SSHClient) {
        var wait = SILENCE
        while (true) {
            val t = System.nanoTime(); val p = c.connection.sendGlobalRequest("keepalive@openssh.com", true, ByteArray(0))
            try { p.retrieve(wait, TimeUnit.SECONDS) } catch (e: IOException) {
                if (!c.isConnected) throw e
                if (System.nanoTime() - t > (wait - 1) * 1_000_000_000L) {
                    if (lastData > t) return   // busy: the answer waits behind pictures
                    if (wait == SILENCE) { wait = AGAIN; continue }   // Android may have frozen the app while it waited, so ask once more
                    silent = true; runCatching { link.close() }; throw e
                }
            }   // a refusal is an answer too
            return screen.delay(((System.nanoTime() - t) / 1_000_000).toInt())
        }
    }

    /** Ends it. Safe at any time and more than once; doesn't wait for the network. */
    override fun close() {
        closed = true; val r = rfb; r?.close()
        later(if (r == null) 0 else 1_000) { runCatching { link.close() } }   // a moment for letting go of what is still down
    }
    private companion object { const val SILENCE = 20L; const val AGAIN = 5L }
}

/** Not an address at home, in an office or in a VPN, such as Tailscale's 100.64.0.0/10 and fc00::/7. */
internal fun isPublicAddress(a: InetAddress): Boolean {
    val b = a.address.map { it.toInt() and 0xff }
    return !a.isSiteLocalAddress && !a.isLoopbackAddress && !a.isLinkLocalAddress && !a.isAnyLocalAddress && (if (b.size == 4) b[0] != 0 && !(b[0] == 100 && b[1] in 64..127) else b[0] and 0xfe != 0xfc)
}

/** Whether a VNC server answers on the server's public address, without SSH. It shouldn't: VNC is not encrypted. Takes a few seconds; false when it can't tell. */
internal fun desktopIsExposed(hostname: String, ports: List<Int> = DESKTOP_PORTS, isPublic: (InetAddress) -> Boolean = ::isPublicAddress): Boolean = runCatching {
    val a = InetAddress.getByName(hostname.trim())
    isPublic(a) && ports.any { p -> runCatching { Socket().use { s ->
        s.connect(InetSocketAddress(a, p), 3_000); s.soTimeout = 3_000
        val b = ByteArray(4); var n = 0; while (n < 4) { val k = s.getInputStream().read(b, n, 4 - n); if (k < 0) break; n += k }
        String(b, Charsets.ISO_8859_1) == "RFB "
    } }.getOrDefault(false) }
}.getOrDefault(false)

/**
 * Which part of the desktop shows, and where the pointer is. All in view pixels, except [px], [py] and what [at] returns, which are desktop pixels.
 * [zoom] 1 fits the whole desktop in the view.
 */
class DesktopView {
    private var vw = 0f; private var vh = 0f; private var dw = 0; private var dh = 0
    var zoom = 1f; private set
    /** Where the desktop's top left corner is in the view. */
    var left = 0f; private set
    var top = 0f; private set
    var px = 0f; private set
    var py = 0f; private set

    private val fit get() = if (dw == 0 || dh == 0 || vw <= 0 || vh <= 0) 1f else minOf(vw / dw, vh / dh)
    /** View pixels for each desktop pixel. */
    val scale get() = fit * zoom

    fun setView(w: Float, h: Float) { if (w == vw && h == vh) return; vw = w; vh = h; settle(); if (zoom > 1f) showPointer() }
    /** A new desktop shows whole, with the pointer in the middle. */
    fun setDesktop(w: Int, h: Int) { if (w == dw && h == dh) return; dw = w; dh = h; zoom = 1f; px = w / 2f; py = h / 2f; settle() }

    /** Zooms by [factor] around (x, y), which stays where it is under the fingers. */
    fun zoomBy(factor: Float, x: Float, y: Float) {
        val before = scale; zoom = (zoom * factor).coerceIn(1f, maxOf(1f, 4f / fit))   // up to 4 view pixels for one of the desktop
        left = x - (x - left) * scale / before; top = y - (y - top) * scale / before; settle()
    }
    fun pan(dx: Float, dy: Float) { left += dx; top += dy; settle() }

    /** The desktop pixel at a place in the view. */
    fun at(x: Float, y: Float) = Pair(((x - left) / scale).coerceIn(0f, maxOf(0f, dw - 1f)), ((y - top) / scale).coerceIn(0f, maxOf(0f, dh - 1f)))

    /** Trackpad: the finger moved this far in the view. The desktop scrolls along when the pointer would leave the view. */
    fun movePointer(dx: Float, dy: Float) = setPointer(px + dx / scale, py + dy / scale, true)
    /** [show]: the desktop scrolls so that the pointer is in the view. */
    fun setPointer(x: Float, y: Float, show: Boolean) { px = x.coerceIn(0f, maxOf(0f, dw - 1f)); py = y.coerceIn(0f, maxOf(0f, dh - 1f)); if (show) showPointer() }

    /** A mouse or a tap at a place in the view. The desktop stays where it is, or the place would be another one a moment later. */
    fun pointAt(x: Float, y: Float) { val (a, b) = at(x, y); px = a; py = b }

    private fun showPointer() {
        val edge = minOf(48f, vw / 4, vh / 4); val x = left + px * scale; val y = top + py * scale
        left += x.coerceIn(edge, maxOf(edge, vw - edge)) - x; top += y.coerceIn(edge, maxOf(edge, vh - edge)) - y; settle()
    }
    /** No empty space beside the desktop when it is larger than the view; in the middle when it is smaller. */
    private fun settle() {
        val w = dw * scale; val h = dh * scale
        left = if (w <= vw) (vw - w) / 2 else left.coerceIn(vw - w, 0f); top = if (h <= vh) (vh - h) / 2 else top.coerceIn(vh - h, 0f)
    }
}

/**
 * What fingers on the picture do. Give it every change with [touch], and call [tick] at [deadline] when there is one. Not for a mouse.
 * View only: one finger moves the picture, two zoom it. In control: a tap clicks, two fingers tap for a right-click or slide to scroll,
 * and tapping twice, holding and sliding drags. [trackpad]: one finger moves the pointer, and not the picture.
 * All places are in the view, in dp. Times are in milliseconds and only go up.
 */
class DesktopFingers {
    sealed interface Action
    data class Pan(val x: Float, val y: Float) : Action
    data class Zoom(val by: Float, val x: Float, val y: Float) : Action
    /** Moves the pointer by this much. */
    data class Move(val x: Float, val y: Float) : Action
    /** Moves the pointer to this place in the view. */
    data class Point(val x: Float, val y: Float) : Action
    /** 0: let go. 1: left. 4: right. */
    data class Button(val down: Int) : Action
    /** Notches of a mouse wheel. */
    data class Scroll(val right: Int, val down: Int) : Action
    data class At(val x: Float, val y: Float)

    var control = false
    var trackpad = true
    /** When [tick] has to be called, if nothing else happens before. */
    var deadline: Long? = null; private set

    private var last = emptyList<At>(); private var began = 0L; private var start = At(0f, 0f)
    private var moved = 0f; private var most = 0; private var slid = At(0f, 0f); private var apart = 0f; private var wheel = At(0f, 0f)
    private var carrying = false            // the button is down since the tap before this touch
    private var zooming: Boolean? = null    // two fingers: false is scrolling, null is not clear yet

    private fun middle(p: List<At>) = At(p.map { it.x }.average().toFloat(), p.map { it.y }.average().toFloat())
    private fun spread(p: List<At>) = if (p.size < 2) 0f else hypot(p[0].x - p[1].x, p[0].y - p[1].y)

    /** [now]: all fingers that are down, always in the same order. */
    fun touch(now: List<At>, time: Long): List<Action> {
        val out = tick(time).toMutableList()
        if (now.size != last.size) { count(now, time, out); last = now; return out }
        if (now.isEmpty()) return out
        val a = middle(last); val b = middle(now); val dx = b.x - a.x; val dy = b.y - a.y
        slid = At(slid.x + dx, slid.y + dy); moved = maxOf(moved, hypot(slid.x, slid.y))
        if (now.size == 1 && most == 1 && moved > SLOP) {
            out += if (!control || !trackpad && !carrying) Pan(dx, dy) else if (trackpad) Move(dx, dy) else Point(b.x, b.y)
        } else if (now.size == 2) {
            val was = spread(last); val wide = spread(now)
            if (zooming == null) { if (abs(wide - apart) > 20) zooming = true else if (control && moved > SLOP) zooming = false }
            if (!control || zooming == true) { if (was > 0 && wide > 0) out += Zoom(wide / was, b.x, b.y); out += Pan(dx, dy) }
            else if (zooming == false) wheel(dx, dy)?.let { out += it }
        }
        last = now
        return out
    }

    /** Fingers that slid this far, as notches of a wheel. The rest counts for the next time. */
    fun wheel(dx: Float, dy: Float): Scroll? {
        wheel = At(wheel.x - dx, wheel.y - dy)
        val n = Scroll((wheel.x / NOTCH).toInt(), (wheel.y / NOTCH).toInt())
        wheel = At(wheel.x - n.right * NOTCH, wheel.y - n.down * NOTCH)
        return n.takeIf { it.right != 0 || it.down != 0 }
    }

    private fun count(now: List<At>, time: Long, out: MutableList<Action>) {
        if (last.isEmpty()) {
            val before = start; began = time; moved = 0f; most = 0; zooming = null; start = now[0]
            if (deadline != null) {
                deadline = null
                if (trackpad || hypot(start.x - before.x, start.y - before.y) <= NEAR) carrying = true else out += Button(0)   // another place is another tap
            }
        }
        most = maxOf(most, now.size); slid = At(0f, 0f); wheel = At(0f, 0f); apart = spread(now)
        if (carrying && now.size > 1) { carrying = false; out += Button(0) }   // not a drag after all
        if (now.isNotEmpty()) return
        val tap = control && time - began < TAP && moved <= SLOP && zooming == null
        if (carrying) { carrying = false; out += Button(0); if (tap) { out += Button(1); out += Button(0) } }   // a double-click
        else if (tap && most <= 2) {
            if (!trackpad) out += Point(start.x, start.y)
            if (most == 1) { out += Button(1); deadline = time + SECOND_TAP } else { out += Button(4); out += Button(0) }
        }
    }

    /** Lets go of the button when no second tap came in time. */
    fun tick(time: Long): List<Action> { if (time < (deadline ?: return emptyList())) return emptyList(); deadline = null; return listOf(Button(0)) }

    /** The touch was taken away, for example by a phone call. */
    fun cancel(): List<Action> {
        val held = carrying || deadline != null
        last = emptyList(); carrying = false; deadline = null; most = 0
        return if (held) listOf(Button(0)) else emptyList()
    }

    companion object { const val TAP = 300L; const val SECOND_TAP = 250L; const val SLOP = 8f; const val NOTCH = 24f; const val NEAR = 24f }
}
