package com.picad.netssh

// Remote desktop: a small VNC client (the RFB protocol, RFC 6143, and the extensions listed at rfbproto on GitHub).
// Our own code on purpose: the usual library is GPL. One source for the Android and the Windows app, so no Android imports here.
// NETSSH/Rfb.swift in the iOS repo is the same client in Swift; keep the two in step.
// It only ever talks through an SSH connection (Desktop.kt). Everything the server sends is checked before it is used.

import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

/** The server wants another password. Connect again to try the next one. */
class RfbPasswordRefused : SshError("The desktop didn't accept that password.")

/** Whatever is on this port, it is not a VNC server that answers. */
class RfbNotVnc(message: String) : SshError(message)
/** The SSH server doesn't let anyone through to this port. */
class DesktopForbidden(message: String, cause: Throwable) : SshError(message, cause)

/** [user] is only used by a Mac, which wants an account on it. A VNC server wants just a password. */
class RfbLogin(val user: String, val password: String)

/** Trades sharpness for speed. AUTO is good for most connections. */
enum class RfbQuality(val label: String, internal val jpeg: Int, internal val compress: Int) {
    AUTO("Auto", 6, 6), LOW("Low", 2, 9), MEDIUM("Medium", 5, 6), HIGH("High", 9, 2);
    companion object { fun of(label: String?) = entries.firstOrNull { it.label == label } ?: AUTO }
}

/** The remote screen. Each pixel is 0xffRRGGBB. The connection writes [pixels] while the screen reads it. */
class RfbScreen(val width: Int, val height: Int) { val pixels = IntArray(width * height) { BLACK } }
/** The mouse pointer's picture as 0xAARRGGBB; (hotX, hotY) is the point that clicks. Empty when the server hides it. */
class RfbCursor(val width: Int, val height: Int, val hotX: Int, val hotY: Int, val pixels: IntArray)

private const val BLACK = 0xff000000.toInt()

/** What the connection tells the screen, on the connection's own thread. */
interface RfbEvents {
    /** Asks for the login and waits for the user. Throw [SignInCancelled] when they cancel. */
    fun login(wantsUser: Boolean): RfbLogin
    /** Connected, or the desktop has another size now. */
    fun opened(screen: RfbScreen, name: String)
    /** This part of the screen has new pixels. */
    fun updated(x: Int, y: Int, w: Int, h: Int)
    fun cursor(c: RfbCursor) {}
    /** Something else moved the pointer: a person or a program on the same desktop. */
    fun pointer(x: Int, y: Int) {}
    /** Text was copied on the desktop. */
    fun clipboard(text: String) {}
    fun bell() {}
}

/** Key codes (X keysyms) for keys that aren't characters. */
object RfbKeys {
    const val BACKSPACE = 0xff08; const val TAB = 0xff09; const val RETURN = 0xff0d; const val ESCAPE = 0xff1b; const val DELETE = 0xffff; const val INSERT = 0xff63
    const val HOME = 0xff50; const val LEFT = 0xff51; const val UP = 0xff52; const val RIGHT = 0xff53; const val DOWN = 0xff54; const val PAGE_UP = 0xff55; const val PAGE_DOWN = 0xff56; const val END = 0xff57
    const val SHIFT = 0xffe1; const val CTRL = 0xffe3; const val CAPS_LOCK = 0xffe5; const val ALT = 0xffe9; const val SUPER = 0xffeb
    /** F1 to F12. */
    fun f(n: Int) = 0xffbd + n
    fun of(codePoint: Int): Int = when (codePoint) {
        '\n'.code, '\r'.code -> RETURN; '\t'.code -> TAB; '\b'.code -> BACKSPACE; 0x1b -> ESCAPE; 0x7f -> DELETE
        in 0x20..0x7e, in 0xa0..0xff -> codePoint
        else -> 0x01000000 or codePoint
    }
}

/**
 * One connection. [run] does everything and returns when it ends. The rest can be called from any thread and never waits.
 * It starts as view only: nothing the user does reaches the desktop until [control] is true.
 * [jpeg] turns a JPEG picture into width*height pixels, or null when it is broken or has another size.
 */
class RfbClient(input: InputStream, output: OutputStream, private val events: RfbEvents, private val jpeg: (ByteArray, Int, Int) -> IntArray?,
    private val formats: List<Int> = listOf(COPY_RECT, TIGHT, ZRLE, RAW)) : Closeable {
    private val inp = DataInputStream(BufferedInputStream(input, 64 * 1024))
    private val out = RfbSender(output) { runCatching { inp.close() } }
    private var screen = RfbScreen(0, 0)
    private var name = ""
    private val tight = Array(4) { Unzip() }
    private val zrle = Unzip()

    // ---- What the user does ----
    private val lock = Any()
    private val keysDown = linkedSetOf<Int>()
    private var buttons = 0; private var px = 0; private var py = 0
    private var offered: String? = null   // the text the desktop may still ask for
    private var serverCaps = 0
    @Volatile private var ready = false

    /** False: view only. Turning it off also lets go of every key and button that is still down. */
    var control = false
        get() = synchronized(lock) { field }
        set(on) = synchronized(lock) { if (field && !on) { if (ready) { out.dropInput(); letGo() }; offered = null }; field = on }

    /** False while nobody can see the desktop: then no pictures are asked for. */
    var watching = true
        get() = synchronized(lock) { field }
        set(on) = synchronized(lock) { if (field == on) return@synchronized; field = on; if (ready) { if (out.continuous) sendOnItsOwn(on); if (on) request(false) } }

    @Volatile var quality = RfbQuality.AUTO
        set(q) { field = q; if (ready) { sendEncodings(); request(false) } }

    private fun letGo() {
        keysDown.toList().asReversed().forEach { sendKey(it, false) }; keysDown.clear()
        if (buttons != 0 || out.dropped) { buttons = 0; out.dropped = false; out.pointer(px, py, 0) }
    }
    /** Lets go of every key and button that is still down, for when the user looks away. */
    fun release() = synchronized(lock) { if (allowed()) letGo() }

    /** Also takes back what still waits to be sent, for when the user leaves. */
    fun forget() = synchronized(lock) { if (allowed()) { out.dropInput(); letGo() } }

    /** Whether the user's input goes to the desktop now. Only with [lock]. */
    private fun allowed() = ready && control

    /** [buttons]: 1 left, 2 middle, 4 right, added up. The place is kept inside the screen. */
    fun pointer(x: Int, y: Int, buttons: Int) = synchronized(lock) {
        if (!allowed()) return@synchronized
        val s = screen; px = x.coerceIn(0, maxOf(0, s.width - 1)); py = y.coerceIn(0, maxOf(0, s.height - 1)); this.buttons = buttons and 7
        out.pointer(px, py, this.buttons)
    }
    /** Turns the mouse wheel. Positive [down] shows what is further down, positive [right] what is further right. */
    fun scroll(x: Int, y: Int, down: Int, right: Int = 0) = synchronized(lock) {
        if (!allowed()) return@synchronized
        pointer(x, y, buttons)
        fun turn(n: Int, less: Int, more: Int) = repeat(minOf(kotlin.math.abs(n), 20)) { out.pointer(px, py, buttons or if (n < 0) less else more); out.pointer(px, py, buttons) }
        turn(down, 8, 16); turn(right, 32, 64)
    }
    fun key(sym: Int, down: Boolean) = synchronized(lock) {
        if (!allowed() || !down && sym !in keysDown) return@synchronized
        if (down) keysDown += sym else keysDown -= sym
        sendKey(sym, down)
    }
    /** Presses and lets go of [sym], with [held] keys such as Ctrl around it. */
    fun press(sym: Int, held: List<Int> = emptyList()) = synchronized(lock) {
        val mine = held.filter { it !in keysDown }
        mine.forEach { key(it, true) }; key(sym, true); key(sym, false); mine.asReversed().forEach { key(it, false) }
    }
    fun type(text: String) = synchronized(lock) { text.replace("\r\n", "\n").codePoints().forEach { press(RfbKeys.of(it)) } }

    /** Puts [text] on the desktop's clipboard. Letters outside Western European need a server that knows the newer clipboard. */
    fun sendClipboard(text: String) = synchronized(lock) {
        if (!allowed()) return@synchronized
        if (serverCaps and TEXT != 0 && serverCaps and NOTIFY != 0) { offered = text; out.cutText(NOTIFY or TEXT); return@synchronized }
        // x11vnc says it knows the newer clipboard but drops what comes that way. So the old message always goes first.
        out.message(6) { write(ByteArray(3)); val b = text.replace("\r\n", "\n").toByteArray(Charsets.ISO_8859_1); writeInt(b.size); write(b) }
        if (serverCaps and TEXT != 0 && serverCaps and PROVIDE != 0 && text.any { it.code > 0xff }) provide(text)
    }
    private fun provide(text: String) {
        val u = text.replace("\r\n", "\n").replace("\n", "\r\n").toByteArray() + 0
        val z = Deflater(); val packed = ByteArrayOutputStream(); val buf = ByteArray(8192)
        z.setInput(ByteArrayOutputStream().also { DataOutputStream(it).run { writeInt(u.size); write(u) } }.toByteArray())
        // Flushed but not finished: LibVNCServer takes the end of the stream for an error and hangs up.
        do { val n = z.deflate(buf, 0, buf.size, Deflater.SYNC_FLUSH); packed.write(buf, 0, n) } while (n == buf.size); z.end()
        out.cutText(PROVIDE or TEXT, RfbSender.TEXT) { write(packed.toByteArray()) }
    }

    private fun sendKey(sym: Int, down: Boolean) = out.message(4, if (down) RfbSender.KEY_DOWN else RfbSender.OTHER) { writeByte(if (down) 1 else 0); writeShort(0); writeInt(sym) }

    // ---- The connection ----
    /** Lets go of what is still down first. The connection to the server has to be closed too, in case it hangs. */
    override fun close() { synchronized(lock) { forget(); offered = null; ready = false }; out.close() }

    fun run() {
        try {
            handshake()
            out.within(PERSON)
            open(inp.readUnsignedShort(), inp.readUnsignedShort())
            inp.skipExactly(16)   // the server's own pixel format; we ask for ours
            name = text(1024)
            out.message(0) { write(ByteArray(3)); writeByte(32); writeByte(24); writeByte(0); writeByte(1); repeat(3) { writeShort(255) }; writeByte(16); writeByte(8); writeByte(0); write(ByteArray(3)) }
            out.within(0)
            val sent = quality; sendEncodings()
            events.opened(screen, name)
            out.asker = { if (watching) request(true) }
            synchronized(lock) { ready = true; if (watching) request(false) }
            if (quality != sent) sendEncodings()   // chosen in between
            while (true) message()
        } catch (e: SshError) { throw e }
        catch (e: DataFormatException) { throw broken(e) }
        catch (e: OutOfMemoryError) { throw SshError("This desktop needs more memory than there is.", e) }
        catch (e: IOException) {
            out.problem?.let { throw if (greeted) SshError(it, e) else RfbNotVnc(it) }
            if (e is net.schmizz.sshj.common.SSHException) throw e   // it knows better why
            "The desktop connection was closed by the server.".let { throw if (greeted) SshError(it, e) else RfbNotVnc(it) }
        }
        finally { close(); tight.forEach { it.end() }; zrle.end() }
    }

    private var greeted = false
    private fun handshake() {
        out.within(GREETING)
        val hello = ByteArray(12).also { inp.readFully(it) }.toString(Charsets.ISO_8859_1)
        val m = Regex("RFB (\\d{3})\\.(\\d{3})\n").matchEntire(hello) ?: throw RfbNotVnc("The answer did not come from a VNC server. Check the screen's port.")
        greeted = true; out.within(PERSON)   // x11vnc asks the person before it says anything else
        val major = m.groupValues[1].toInt(); val minor = m.groupValues[2].toInt()
        // A Mac says 3.889. Some servers say 4 or 5 but talk 3.8.
        val v = when { major < 3 -> throw SshError("This VNC server is too old."); major > 3 || minor >= 8 -> 8; minor == 7 -> 7; else -> 3 }
        out.raw("RFB 003.00$v\n".toByteArray())
        val type = if (v == 3) inp.readInt().also { if (it == 0) refused() } else {
            val n = inp.readUnsignedByte(); if (n == 0) refused()
            val offers = ByteArray(n).also { inp.readFully(it) }.map { it.toInt() and 0xff }
            // A Mac's account comes before its separate VNC password, because everyone with a Mac has one.
            (listOf(NONE, MAC_ACCOUNT, VNC_PASSWORD).firstOrNull { it in offers } ?: throw SshError("This desktop only offers sign-ins that NET SSH doesn't have. Since SSH already protects it, set its VNC server to no password or a VNC password."))
                .also { out.raw(byteArrayOf(it.toByte())) }
        }
        out.within(STEP)
        when (type) { NONE -> if (v < 8) return done(); VNC_PASSWORD -> vncPassword(); MAC_ACCOUNT -> macAccount(); else -> throw SshError("This desktop's sign-in isn't supported.") }
        out.within(PERSON)
        if (inp.readInt() != 0) {
            val why = if (v >= 8) text(300) else ""
            if (type != NONE && !why.contains("too many", true)) throw RfbPasswordRefused()
            throw SshError("The desktop refused the connection" + if (why.isBlank()) "." else ": $why")
        }
        done()
    }
    /** Shared: others who watch or use this desktop stay connected. */
    private fun done() = out.raw(byteArrayOf(1))
    private fun refused(): Nothing { val why = text(300); throw SshError("The desktop refused the connection" + if (why.isBlank()) "." else ": $why") }

    /** The user may take their time. */
    private fun login(wantsUser: Boolean): RfbLogin { out.within(0); return events.login(wantsUser).also { out.within(STEP) } }

    private fun vncPassword() {
        val challenge = ByteArray(16).also { inp.readFully(it) }
        // DES with the bits of each key byte the other way round, as every VNC server does it. Weak, but SSH protects it.
        val pw = login(false).password.toByteArray(Charsets.ISO_8859_1)
        val key = ByteArray(8) { i -> pw.getOrElse(i) { 0 }.let { (Integer.reverse(it.toInt() and 0xff) ushr 24).toByte() } }
        out.raw(Cipher.getInstance("DES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "DES")) }.doFinal(challenge))
    }

    /** Apple's sign-in: a shared secret (Diffie-Hellman) encrypts the name and password of an account on the Mac. */
    private fun macAccount() {
        val g = inp.readUnsignedShort(); val n = inp.readUnsignedShort()
        if (n !in 16..512) throw broken()
        val p = BigInteger(1, ByteArray(n).also { inp.readFully(it) }); val theirs = BigInteger(1, ByteArray(n).also { inp.readFully(it) })
        if (p.signum() == 0) throw broken()
        val login = login(true); val rng = SecureRandom()
        val mine = BigInteger(1, ByteArray(n).also { rng.nextBytes(it) })
        val key = MessageDigest.getInstance("MD5").digest(theirs.modPow(mine, p).fixed(n))
        val plain = ByteArray(128).also { rng.nextBytes(it) }
        for ((at, s) in listOf(0 to login.user, 64 to login.password)) { val b = s.toByteArray().let { it.copyOf(minOf(it.size, 63)) }; b.copyInto(plain, at); plain[at + b.size] = 0 }
        out.raw(Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES")) }.doFinal(plain) + BigInteger.valueOf(g.toLong()).modPow(mine, p).fixed(n))
    }
    private fun BigInteger.fixed(n: Int): ByteArray { val b = toByteArray(); return ByteArray(n) { i -> b.getOrElse(b.size - n + i) { 0 } } }

    private fun sendEncodings() {
        val q = quality
        val list = formats + listOf(LAST_RECT, DESKTOP_SIZE, CURSOR, POINTER_POS, VMWARE_POINTER_POS, FENCE, CONTINUOUS_UPDATES, EXTENDED_CLIPBOARD, -32 + q.jpeg, -256 + q.compress)
        out.message(2) { writeByte(0); writeShort(list.size); list.forEach { writeInt(it) } }
    }
    private fun request(incremental: Boolean) = screen.let { s -> out.message(3, if (incremental) RfbSender.ASK else RfbSender.ASK_ALL) { writeByte(if (incremental) 1 else 0); writeInt(0); writeShort(s.width); writeShort(s.height) } }
    /** The server can send without being asked each time. */
    private fun sendOnItsOwn(on: Boolean) = screen.let { s -> out.message(150, RfbSender.REPLY) { writeByte(if (on) 1 else 0); writeInt(0); writeShort(s.width); writeShort(s.height) } }

    private fun message() {
        when (val type = inp.readUnsignedByte()) {
            0 -> { out.receiving = true; try { update() } finally { out.receiving = false } }
            1 -> { inp.skipExactly(3); inp.skipExactly(inp.readUnsignedShort() * 6) }   // colour table: we never use one
            2 -> events.bell()
            3 -> cutText()
            150 -> synchronized(lock) { if (!out.continuous) { out.continuous = true; if (watching) sendOnItsOwn(true) } }   // also its answer to being told to stop
            248 -> { inp.skipExactly(3); val flags = inp.readInt(); val b = ByteArray(inp.readUnsignedByte()).also { inp.readFully(it) }
                if (flags < 0) out.message(248, RfbSender.REPLY) { write(ByteArray(3)); writeInt(flags and 7); writeByte(b.size); write(b) } }
            else -> throw SshError("The desktop sent something NET SSH doesn't understand ($type).")
        }
    }

    private fun open(w: Int, h: Int) {
        if (w.toLong() * h > maxPixels) throw SshError("This desktop is too large to show ($w × $h).")
        val s = try { RfbScreen(w, h) } catch (e: OutOfMemoryError) { throw SshError("This desktop is too large to show ($w × $h).", e) }
        synchronized(lock) { screen = s }
    }

    private fun update() {
        inp.skipExactly(1); val n = inp.readUnsignedShort()
        // Ask for the next one now, so the server can work on it while this one is on its way.
        if (!out.continuous && watching) request(true)
        var resized = false; var i = 0
        while (n == 0xffff || i < n) {
            i++
            val x = inp.readUnsignedShort(); val y = inp.readUnsignedShort(); val w = inp.readUnsignedShort(); val h = inp.readUnsignedShort()
            when (val enc = inp.readInt()) {
                LAST_RECT -> break
                DESKTOP_SIZE -> if (w != screen.width || h != screen.height) { open(w, h); resized = true; events.opened(screen, name) }
                CURSOR -> cursor(x, y, w, h)
                POINTER_POS, VMWARE_POINTER_POS -> events.pointer(x, y)
                else -> {
                    if (x + w > screen.width || y + h > screen.height) throw broken()
                    if (w > 0 && h > 0) {
                        when (enc) { RAW -> raw(x, y, w, h); COPY_RECT -> copy(x, y, w, h); TIGHT -> tight(x, y, w, h); ZRLE -> zrle(x, y, w, h); else -> throw broken() }
                        events.updated(x, y, w, h)
                    } else if (enc == ZRLE) inp.skipExactly(inp.readInt()) else if (enc == COPY_RECT) inp.skipExactly(4)
                }
            }
        }
        if (resized) synchronized(lock) { if (watching) { if (out.continuous) sendOnItsOwn(true); request(false) } }
    }

    // ---- Pictures ----
    private fun raw(x: Int, y: Int, w: Int, h: Int) {
        val row = ByteArray(w * 4); val s = screen
        for (r in y until y + h) { inp.readFully(row); for (c in 0 until w) s.pixels[r * s.width + x + c] = bgr(row, c * 4) }
    }
    private fun copy(x: Int, y: Int, w: Int, h: Int) {
        val fx = inp.readUnsignedShort(); val fy = inp.readUnsignedShort(); val s = screen
        if (fx + w > s.width || fy + h > s.height) throw broken()
        for (i in 0 until h) { val r = if (fy < y) h - 1 - i else i; System.arraycopy(s.pixels, (fy + r) * s.width + fx, s.pixels, (y + r) * s.width + x, w) }
    }
    private fun fill(x: Int, y: Int, w: Int, h: Int, color: Int) { val s = screen; for (r in y until y + h) s.pixels.fill(color, r * s.width + x, r * s.width + x + w) }

    private fun cursor(hotX: Int, hotY: Int, w: Int, h: Int) {
        if (w > 512 || h > 512) throw broken()
        val b = ByteArray(w * h * 4).also { inp.readFully(it) }; val line = (w + 7) / 8; val mask = ByteArray(line * h).also { inp.readFully(it) }
        events.cursor(RfbCursor(w, h, hotX, hotY, IntArray(w * h) { i -> if (mask[i / w * line + i % w / 8].toInt() shr (7 - i % w % 8) and 1 == 1) bgr(b, i * 4) else 0 }))
    }

    private fun tight(x: Int, y: Int, w: Int, h: Int) {
        val control = inp.readUnsignedByte()
        for (i in 0..3) if (control shr i and 1 == 1) tight[i].restart()
        val kind = control shr 4; val s = screen
        if (kind == 8) return fill(x, y, w, h, rgb(ByteArray(3).also { inp.readFully(it) }, 0))
        if (kind == 9) {
            if (w.toLong() * h > MAX_JPEG) throw broken()
            val b = bytes(compactLength())
            val p = jpeg(b, w, h)?.takeIf { it.size == w * h } ?: throw broken()
            for (r in 0 until h) System.arraycopy(p, r * w, s.pixels, (y + r) * s.width + x, w)
            return
        }
        if (kind > 7) throw broken()
        val filter = if (kind and 4 != 0) inp.readUnsignedByte() else 0
        // Row by row, so a few bytes can't ask for the memory of a whole screen.
        fun rows(line: Int, draw: (ByteArray, Int) -> Unit) {
            val row = ByteArray(line)
            if (line * h.toLong() < 12) { for (r in 0 until h) { inp.readFully(row); draw(row, (y + r) * s.width + x) }; return }
            val z = tight[kind and 3]; z.feed(inp, compactLength())
            for (r in 0 until h) { z.readFully(row); draw(row, (y + r) * s.width + x) }; z.finish()
        }
        when (filter) {
            0 -> rows(w * 3) { d, at -> for (c in 0 until w) s.pixels[at + c] = rgb(d, c * 3) }
            1 -> {
                val n = inp.readUnsignedByte() + 1; val b = ByteArray(n * 3).also { inp.readFully(it) }; val colors = IntArray(256) { if (it < n) rgb(b, it * 3) else BLACK }
                if (n <= 2) rows((w + 7) / 8) { d, at -> for (c in 0 until w) s.pixels[at + c] = colors[d[c / 8].toInt() shr (7 - c % 8) and 1] }
                else rows(w) { d, at -> for (c in 0 until w) s.pixels[at + c] = colors[d[c].toInt() and 0xff] }
            }
            2 -> {   // each value is the difference from a guess made out of its neighbours
                var above = IntArray(w * 3); var line = IntArray(w * 3)
                rows(w * 3) { d, at ->
                    for (i in 0 until w * 3) {
                        val left = if (i < 3) 0 else line[i - 3]; val corner = if (i < 3) 0 else above[i - 3]
                        line[i] = (d[i] + (left + above[i] - corner).coerceIn(0, 255)) and 0xff
                    }
                    for (c in 0 until w) s.pixels[at + c] = BLACK or (line[c * 3] shl 16) or (line[c * 3 + 1] shl 8) or line[c * 3 + 2]
                    val t = above; above = line; line = t
                }
            }
            else -> throw broken()
        }
    }
    /** At most 4 MB: that is all its three bytes can say. */
    private fun compactLength(): Int {
        var n = 0
        for (shift in listOf(0, 7, 14)) { val b = inp.readUnsignedByte(); if (shift == 14) return n or (b shl 14); n = n or (b and 0x7f shl shift); if (b < 0x80) return n }
        return n
    }

    private fun zrle(x: Int, y: Int, w: Int, h: Int) {
        val size = inp.readInt(); if (size < 0 || size > w.toLong() * h * 5 + 65_536) throw broken()
        val z = zrle; z.feed(inp, size); val s = screen; val colors = IntArray(128)
        for (ty in y until y + h step 64) for (tx in x until x + w step 64) {
            val tw = minOf(64, x + w - tx); val th = minOf(64, y + h - ty); val kind = z.byte()
            val n = kind and 127
            if (kind == 1) { fill(tx, ty, tw, th, z.pixel()); continue }
            if (kind in 17..127 || kind == 129) throw broken()
            if (kind != 128) for (i in 0 until n) colors[i] = z.pixel()
            if (kind == 0) for (r in ty until ty + th) for (c in tx until tx + tw) s.pixels[r * s.width + c] = z.pixel()
            else if (kind < 128) {
                val bits = when { n == 2 -> 1; n <= 4 -> 2; else -> 4 }
                for (r in ty until ty + th) { var b = 0; var left = 0; for (c in tx until tx + tw) { if (left == 0) { b = z.byte(); left = 8 }; left -= bits; val i = b shr left and ((1 shl bits) - 1); if (i >= n) throw broken(); s.pixels[r * s.width + c] = colors[i] } }
            } else {
                var i = 0; val all = tw * th
                while (i < all) {
                    var run = 1; val color: Int
                    if (kind == 128) { color = z.pixel(); run = z.run() }
                    else { val b = z.byte(); if (b and 127 >= n) throw broken(); color = colors[b and 127]; if (b > 127) run = z.run() }
                    if (run > all - i) throw broken()
                    repeat(run) { s.pixels[(ty + i / tw) * s.width + tx + i % tw] = color; i++ }
                }
            }
        }
        z.finish()
    }

    // ---- Clipboard ----
    private fun cutText() {
        inp.skipExactly(3); val n = inp.readInt()
        if (n >= 0) {
            if (n > MAX_TEXT) return inp.skipExactly(n)
            return events.clipboard(bytes(n).toString(Charsets.ISO_8859_1))
        }
        val size = -n.toLong(); if (size < 4 || size > MAX_TEXT) throw broken()
        val b = bytes(size.toInt()); val d = DataInputStream(ByteArrayInputStream(b)); val flags = d.readInt()
        when {
            flags and CAPS != 0 -> { synchronized(lock) { serverCaps = flags }; out.cutText(CAPS or REQUEST or PEEK or NOTIFY or PROVIDE or TEXT, RfbSender.REPLY) { writeInt(MAX_TEXT) } }
            flags and TEXT == 0 && flags and PEEK == 0 -> {}
            flags and NOTIFY != 0 -> out.cutText(REQUEST or TEXT, RfbSender.REPLY)
            flags and PEEK != 0 -> out.cutText(NOTIFY or if (synchronized(lock) { offered } != null) TEXT else 0, RfbSender.REPLY)
            flags and REQUEST != 0 -> synchronized(lock) { if (!out.textWaits) offered?.let(::provide) }   // asking again while it is on its way gets nothing more
            flags and PROVIDE != 0 -> {
                val z = Unzip()
                try {
                    z.feed(DataInputStream(ByteArrayInputStream(b, 4, b.size - 4)), b.size - 4); val len = z.byte() shl 24 or (z.byte() shl 16) or (z.byte() shl 8) or z.byte()
                    if (len !in 0..MAX_TEXT) return
                    events.clipboard(ByteArray(len).also { z.readFully(it) }.toString(Charsets.UTF_8).trimEnd('\u0000').replace("\r\n", "\n"))
                } finally { z.end() }
            }
        }
    }

    // ---- Small things ----
    /** Grows with what really arrives: the size is only what the server says. */
    private fun bytes(n: Int): ByteArray {
        var b = ByteArray(minOf(n, 65_536)); var at = 0
        while (true) { inp.readFully(b, at, b.size - at); at = b.size; if (at == n) return b; b = b.copyOf(minOf(n.toLong(), at * 2L).toInt()) }
    }
    private fun text(limit: Int): String {
        val n = inp.readInt(); if (n < 0 || n > 1 shl 20) throw broken()
        return bytes(n).toString(Charsets.UTF_8).filter { !it.isISOControl() }.take(limit)
    }
    private fun InputStream.skipExactly(n: Int) { if (n < 0) throw broken(); var left = n; val b = ByteArray(8192); while (left > 0) { val k = read(b, 0, minOf(left, b.size)); if (k < 0) throw EOFException(); left -= k } }

    internal companion object {
        const val NONE = 1; const val VNC_PASSWORD = 2; const val MAC_ACCOUNT = 30
        const val RAW = 0; const val COPY_RECT = 1; const val TIGHT = 7; const val ZRLE = 16
        const val DESKTOP_SIZE = -223; const val LAST_RECT = -224; const val POINTER_POS = -232; const val CURSOR = -239; const val FENCE = -312; const val CONTINUOUS_UPDATES = -313
        const val VMWARE_POINTER_POS = 0x574d5666; const val EXTENDED_CLIPBOARD = 0xc0a1e5ce.toInt()
        const val TEXT = 1; const val CAPS = 1 shl 24; const val REQUEST = 1 shl 25; const val PEEK = 1 shl 26; const val NOTIFY = 1 shl 27; const val PROVIDE = 1 shl 28
        const val MAX_PIXELS = 8192L * 8192 / 2; const val MAX_JPEG = 4096L * 2304; const val MAX_TEXT = 1 shl 20
        /** The old and the new screen have to fit side by side for a moment. */
        val maxPixels get() = minOf(MAX_PIXELS, Runtime.getRuntime().maxMemory() / 12)
        /** Seconds to wait for the server. PERSON: someone at the desktop may have to allow the connection first. */
        const val GREETING = 10; const val STEP = 15; const val PERSON = 120
        fun broken(e: Throwable? = null) = SshError("The desktop sent a picture that NET SSH can't read.", e)
        fun rgb(b: ByteArray, i: Int) = BLACK or (b[i].toInt() and 0xff shl 16) or (b[i + 1].toInt() and 0xff shl 8) or (b[i + 2].toInt() and 0xff)
        fun bgr(b: ByteArray, i: Int) = BLACK or (b[i + 2].toInt() and 0xff shl 16) or (b[i + 1].toInt() and 0xff shl 8) or (b[i].toInt() and 0xff)
    }

    /** One zlib stream that goes on over many pictures. */
    private class Unzip {
        private var z = Inflater(); private val buf = ByteArray(16_384); private var pos = 0; private var end = 0
        private var from: DataInputStream? = null; private var left = 0; private val chunk = ByteArray(16_384)
        fun restart() { z.end(); z = Inflater(); pos = 0; end = 0 }
        fun end() = z.end()
        /** The next [size] bytes of [from] belong to this stream. They are read as they are needed. */
        fun feed(from: DataInputStream, size: Int) { this.from = from; left = size }
        private fun more(): Boolean {
            pos = 0
            while (true) {
                end = z.inflate(buf); if (end > 0) return true
                if (left == 0 || !z.needsInput()) return false
                val k = minOf(left, chunk.size); from!!.readFully(chunk, 0, k); left -= k; z.setInput(chunk, 0, k)
            }
        }
        fun byte(): Int { if (pos == end && !more()) throw broken(); return buf[pos++].toInt() and 0xff }
        fun pixel(): Int { val b = byte(); val g = byte(); return BLACK or (byte() shl 16) or (g shl 8) or b }
        fun run(): Int { var n = 1; while (true) { val b = byte(); n += b; if (n > 64 * 64) throw broken(); if (b < 255) return n } }
        fun readFully(b: ByteArray) { var at = 0; while (at < b.size) { if (pos == end && !more()) throw broken(); val k = minOf(b.size - at, end - pos); System.arraycopy(buf, pos, b, at, k); pos += k; at += k } }
        /** Takes in what is left of the input, so the stream is right for the next picture. */
        fun finish() { if (pos != end || more() || left > 0) throw broken() }
    }
}

/** Sends from its own thread, so nothing the user does waits for the network. Pointer moves that wait are replaced by the newest one. */
private class RfbSender(private val output: OutputStream, private val done: () -> Unit) : Closeable {
    /** [kind]: the buttons of a pointer message, or one of the numbers below. */
    private class Message(val bytes: ByteArray, val kind: Int)
    private val lock = Object(); private val waiting = ArrayDeque<Message>(); private var closed = false
    private var replies = 0L; private var ask: Message? = null; private var until = 0L
    /** Why it gave up, if it did. */
    @Volatile var problem: String? = null; private set
    /** A pointer message was taken back, so the server may think that a button is down. */
    var dropped = false
    /** The clipboard's text has not been sent yet. */
    var textWaits = false; get() = synchronized(lock) { field }; private set
    /** Asks for the next picture. A far server that only sends when asked would show a few pictures a second otherwise. */
    var asker: (() -> Unit)? = null
    @Volatile var continuous = false
    @Volatile var receiving = false
        set(v) { field = v; busy() }
    private var busyUntil = 0L; private var lastAsk = 0L
    private fun busy() = synchronized(lock) { val idle = System.nanoTime() > busyUntil; busyUntil = System.nanoTime() + 1_500_000_000; if (idle) lock.notifyAll() }

    private val worker = thread(name = "vnc-out", isDaemon = true) {
        runCatching {
            while (true) {
                val all = synchronized(lock) {
                    if (waiting.isEmpty() && !closed) pause().let { if (it >= 0) lock.wait(it) }
                    if (closed && waiting.isEmpty()) return@runCatching
                    if (until != 0L && System.nanoTime() > until) { problem = "The desktop doesn't answer. Check that its VNC server is running, and its port."; return@runCatching }
                    waiting.toList().also { waiting.clear(); ask = null; replies = 0; textWaits = false }
                }
                if (all.isEmpty()) { if (synchronized(lock) { val now = System.nanoTime(); !continuous && !receiving && now < busyUntil && now - lastAsk >= ASK_EVERY * 1_000_000 }) asker?.invoke(); continue }
                val b = ByteArrayOutputStream(); all.forEach { b.write(it.bytes) }; output.write(b.toByteArray()); output.flush()
            }
        }
        runCatching { output.close() }; done()
    }
    /** How long there is nothing to do. 0: until something comes, less than 0: nothing. */
    private fun pause(): Long {
        val now = System.nanoTime()
        if (until != 0L) return (until - now) / 1_000_000 + if (until > now) 1 else -1
        return if (asker != null && !continuous && now < busyUntil) ASK_EVERY else 0
    }
    /** The server has this many seconds for its next answer. 0: as long as it likes. */
    fun within(seconds: Int) = synchronized(lock) { until = if (seconds == 0) 0 else System.nanoTime() + seconds * 1_000_000_000L; lock.notifyAll() }

    fun raw(b: ByteArray, kind: Int = OTHER) = synchronized(lock) {
        if (closed) return@synchronized
        when {
            // Only a plain move after a plain move with the same buttons: a click is never lost.
            kind >= 0 -> if (waiting.size > 1 && waiting.last().kind == kind && waiting[waiting.size - 2].kind == kind) waiting.removeLast()
            kind == ASK -> if (ask != null) return@synchronized   // one is enough, and one for everything is more
            kind == ASK_ALL -> ask?.let(waiting::remove)
            kind == TEXT -> textWaits = true
            // A server that asks and asks but never reads would fill the memory.
            kind == REPLY -> { replies += b.size + 64; if (replies > MAX_REPLIES) { problem = "The desktop stopped listening."; closed = true; waiting.clear(); lock.notifyAll(); done(); return@synchronized } }
        }
        val m = Message(b, kind); if (kind == ASK || kind == ASK_ALL) ask = m
        waiting.addLast(m)
        lock.notifyAll()
    }
    fun message(type: Int, kind: Int = OTHER, body: DataOutputStream.() -> Unit) {
        val b = ByteArrayOutputStream(); DataOutputStream(b).run { writeByte(type); body() }
        if (type == 3) synchronized(lock) { lastAsk = System.nanoTime() }
        raw(b.toByteArray(), kind)
    }
    fun pointer(x: Int, y: Int, buttons: Int) { busy(); message(5, buttons) { writeByte(buttons); writeShort(x); writeShort(y) } }
    /** The newer clipboard message: its size is sent as a negative number. */
    fun cutText(flags: Int, kind: Int = OTHER, body: DataOutputStream.() -> Unit = {}) {
        val b = ByteArrayOutputStream(); DataOutputStream(b).run { writeInt(flags); body() }
        message(6, kind) { write(ByteArray(3)); writeInt(-b.size()); write(b.toByteArray()) }
    }
    /** Takes back what the user did and the server hasn't got. Letting go of a key stays: it may be down already. */
    fun dropInput() = synchronized(lock) { if (waiting.removeAll { it.kind >= 0 }) dropped = true; waiting.removeAll { it.kind == KEY_DOWN }; Unit }
    override fun close() = synchronized(lock) { closed = true; lock.notifyAll() }
    companion object {
        const val OTHER = -1; const val ASK = -2; const val ASK_ALL = -3; const val KEY_DOWN = -4; const val TEXT = -5; const val REPLY = -6
        private const val ASK_EVERY = 100L; private const val MAX_REPLIES = 4L shl 20
    }
}
