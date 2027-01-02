package com.picad.netssh.desktop

import androidx.compose.runtime.*
import com.picad.netssh.*
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Codec
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Data
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.FilterMipmap
import org.jetbrains.skia.FilterMode
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.MipmapMode
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.BitSet
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.SwingUtilities
import kotlin.concurrent.thread

// One open remote desktop: its connection, its settings and its questions. The screen is in DesktopScreen.kt. DesktopModel.kt in the Android app does the same there.
// It opens as view only unless the host says otherwise. The rule that nothing is sent then is in RfbClient, not here.

/** The question for the desktop's own password. [from]: what asks. */
class DesktopQuestion(val from: DesktopAsk, val user: String, internal val answer: CompletableFuture<DesktopAnswer?>)
class DesktopAnswer(val login: RfbLogin, val remember: Boolean)

/** Use it on the UI thread. */
class DesktopModel(host: Host, private val app: App) {
    enum class State { CONNECTING, OPEN, ENDED }
    var host by mutableStateOf(host); private set
    var state by mutableStateOf(State.CONNECTING); private set
    /** Why it isn't open, when the state is ENDED. */
    var problem by mutableStateOf(""); private set
    var control by mutableStateOf(false); private set
    /** Whether the desktop has shown since the tab was opened. */
    var seen by mutableStateOf(false); private set
    var delay by mutableStateOf<Int?>(null); private set
    /** Width and height of the desktop. */
    var size by mutableStateOf<Pair<Int, Int>?>(null); private set
    var question by mutableStateOf<DesktopQuestion?>(null); private set
    /** The desktop can be reached without SSH. */
    var exposed by mutableStateOf(false)
    /** Text that was copied on the desktop. It only goes to this PC's clipboard when the user asks. */
    var copied by mutableStateOf<String?>(null); private set
    /** The mouse pointer of the desktop, and where the server says it is. */
    var cursor by mutableStateOf<DesktopCursor?>(null); private set
    var pointer by mutableStateOf<Pair<Int, Int>?>(null); private set
    private var chosen by mutableStateOf(RfbQuality.AUTO)
    var quality: RfbQuality
        get() = chosen
        set(q) { chosen = q; session?.quality = q }

    val picture = DesktopPicture()
    val place = DesktopView()
    val client: RfbClient? get() = session?.client
    /** Whether the user's input goes to the desktop. */
    val ready get() = control && state == State.OPEN
    val status get() = when (state) { State.OPEN -> SessionStatus.CONNECTED; State.CONNECTING -> SessionStatus.CONNECTING; State.ENDED -> SessionStatus.DISCONNECTED }
    /** Closes the tab. */
    var onClose: () -> Unit = ::close

    private var session: DesktopSession? = null
    private var relay: Relay? = null
    /** The last login that was tried, and the one that worked. In memory only; "Remember" also saves it, encrypted like the others. */
    private var tried: DesktopAnswer? = null; private var asked: DesktopAsk? = null; private var typed: DesktopLogin? = null
    /** Where [typed] worked. Another server never gets it. */
    private var typedAt: List<Any?> = emptyList()
    private fun place(h: Host) = listOf(h.hostname, h.port, h.jumpHostId)
    private var visible = true; @Volatile private var closed = false; private var checkedPorts = false

    fun start() {
        if (session != null || closed) return
        val h = Vault.host(host.id) ?: host; host = h
        if (typedAt != place(h)) typed = null
        state = State.CONNECTING; delay = null; tried = null; control = h.desktopViewOnly == false
        val r = Relay(); relay = r
        val s = desktopSession(h, r, ::desktopJpeg, (typed ?: saved)?.port, r::ask)
        session = s; quality = RfbQuality.of(h.desktopQuality); s.control = control; s.watching = visible
        s.start()
    }
    fun reconnect() { if (state == State.ENDED) start() }

    /** It can't be used after this. */
    fun close() {
        if (closed) return
        letGo(); closed = true; reply(null)
        relay?.asking?.interrupt()   // takes back a question that is on the screen
        session?.close(); session = null; relay = null
        picture.put(null)
    }

    fun changeControl(on: Boolean) { letGo(); control = on; session?.control = on }
    /** Nothing may stay down when the user leaves. */
    fun letGo() { keys.clear(); held = 0; client?.release() }
    /** [on]: the user can see it now. If not, no pictures are needed, and what still waits to be sent isn't. */
    fun look(on: Boolean) { if (!on && visible) { letGo(); client?.forget() }; visible = on; session?.watching = on }

    // ---- Mouse and keys ----
    val keys = DesktopKeys { sym, down -> client?.key(sym, down) }
    private var held = 0; private var before = 0
    /**
     * The mouse is at (x, y) of the view with these [buttons] down: 1 left, 2 middle, 4 right, added up.
     * A button that went down elsewhere, or before the desktop was let go, doesn't count until it is pressed again.
     */
    fun mouse(x: Float, y: Float, buttons: Int) {
        val new = buttons and before.inv(); before = buttons
        if (!ready) return
        held = held and buttons or if (beside(x, y)) 0 else new
        place.pointAt(x, y); client?.pointer(place.px.toInt(), place.py.toInt(), held)
    }
    /** Notches of the wheel. */
    fun wheel(x: Float, y: Float, down: Int, right: Int) { if (!ready || beside(x, y)) return; place.pointAt(x, y); client?.scroll(place.px.toInt(), place.py.toInt(), down, right) }
    /** On the empty space around the picture. */
    fun beside(x: Float, y: Float) = (size ?: (0 to 0)).let { (w, h) -> x < place.left - 2 || y < place.top - 2 || x > place.left + w * place.scale + 2 || y > place.top + h * place.scale + 2 }

    fun reply(a: DesktopAnswer?) { if (a != null) tried = a; question?.answer?.complete(a); question = null }
    private val saved get() = Secrets.get(host.desktopAccount).let(DesktopLogin::of)

    // ---- From the connection ----
    /** Hands everything to the UI thread in order, and drops what an earlier connection still says. */
    private inner class Relay : DesktopSession.Screen {
        /** The thread that waits for an answer. */
        @Volatile var asking: Thread? = null
        private fun main(f: () -> Unit) = SwingUtilities.invokeLater { if (relay === this) f() }

        fun ask(from: DesktopAsk): RfbLogin {
            asking = Thread.currentThread()
            try {
                if (closed) throw SignInCancelled()
                val a = CompletableFuture<DesktopAnswer?>(); main { login(from, a) }
                return try { a.get() } catch (_: InterruptedException) { null }?.login ?: throw SignInCancelled()
            } finally { asking = null }
        }
        override fun opened(screen: RfbScreen, name: String) = main { picture.put(screen); size = screen.width to screen.height; place.setDesktop(screen.width, screen.height); shows() }
        override fun updated(x: Int, y: Int, w: Int, h: Int) = picture.touch(x, y, w, h)
        override fun cursor(c: RfbCursor) = main { cursor = DesktopCursor.of(c) }
        override fun pointer(x: Int, y: Int) = main { pointer = x to y }
        override fun clipboard(text: String) = main { copied = text }
        override fun delay(ms: Int) = main { delay = ms }
        override fun ended(problem: String?) = main { over(problem) }
    }

    private fun login(from: DesktopAsk, a: CompletableFuture<DesktopAnswer?>) {
        asked = from
        val known = if (from.refused) null else listOfNotNull(typed, saved).firstOrNull { it.fits(from) }?.login
        if (known != null) { tried = DesktopAnswer(known, false); a.complete(tried); return }
        val user = tried?.login?.user?.ifEmpty { null } ?: saved?.login?.user?.ifEmpty { null } ?: host.username.ifBlank { Vault.identity(host.identityId)?.username ?: "" }
        question = DesktopQuestion(from, user, a)
    }
    private fun shows() {
        seen = true
        if (state == State.OPEN) return   // only another size
        state = State.OPEN
        tried?.let { t ->
            val l = asked?.let { DesktopLogin(it.port, it.wantsUser, t.login) } ?: return@let
            typed = l; typedAt = place(host)
            if (t.remember && Vault.host(host.id) != null) app.save { Secrets.set(host.desktopAccount, l.text) }
        }
        checkPorts()
    }
    private fun over(why: String?) {
        letGo(); reply(null)
        session = null; relay = null; state = State.ENDED; problem = why ?: "The desktop connection was closed."
    }
    /** Once for each time the desktop is opened. */
    private fun checkPorts() {
        if (checkedPorts) return
        checkedPorts = true; val h = host
        thread(name = "desktop-ports", isDaemon = true) { if (desktopIsExposed(h)) SwingUtilities.invokeLater { exposed = true } }
    }
}

private fun pixels(width: Int, height: Int, alpha: ColorAlphaType) = ImageInfo(width, height, ColorType.BGRA_8888, alpha)   // as the numbers 0xAARRGGBB are in memory

class DesktopCursor(val image: Image, val hotX: Int, val hotY: Int) {
    companion object {
        /** Null when the server hides the pointer: the one of this PC shows then. */
        fun of(c: RfbCursor): DesktopCursor? {
            if (c.width <= 0 || c.height <= 0 || c.pixels.size != c.width * c.height || c.pixels.all { it == 0 }) return null
            val b = ByteArray(c.pixels.size * 4); ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().put(c.pixels)
            return DesktopCursor(Image.makeRaster(pixels(c.width, c.height, ColorAlphaType.UNPREMUL), b, c.width * 4), c.hotX, c.hotY)
        }
    }
}

/** The picture of the desktop, in tiles: only the ones that changed are copied and go to the graphics chip again. */
class DesktopPicture {
    private class Tile(val x: Int, val y: Int, val w: Int, val h: Int) { var image: Image? = null }
    private var screen: RfbScreen? = null; private val changed = BitSet()   // both are shared with the connection's thread
    private var tiles = emptyList<Tile>(); private var shown: RfbScreen? = null
    private val waiting = AtomicBoolean(); private val bytes = ByteArray(SIDE * SIDE * 4)
    private val paint = Paint().apply { isAntiAlias = false }   // or lines would show between the tiles
    /** Goes up when there is something new to draw. */
    var version by mutableStateOf(0); private set
    /** How many tiles were copied, for the tests. */
    internal var copies = 0; private set

    private fun wake() { if (waiting.compareAndSet(false, true)) SwingUtilities.invokeLater { waiting.set(false); version++ } }   // once for many small changes
    private fun columns(s: RfbScreen) = (s.width + SIDE - 1) / SIDE

    fun put(s: RfbScreen?) {
        synchronized(this) { screen = s; changed.clear(); if (s != null) changed.set(0, columns(s) * ((s.height + SIDE - 1) / SIDE)) }
        if (s == null) clear() else wake()
    }
    /** On the connection's thread. */
    fun touch(x: Int, y: Int, w: Int, h: Int) {
        synchronized(this) {
            val s = screen ?: return; val right = minOf(x + w, s.width) - 1; val bottom = minOf(y + h, s.height) - 1   // the old one, when a desktop of another size is on its way
            if (right >= x) for (row in y / SIDE..bottom / SIDE) changed.set(row * columns(s) + x / SIDE, row * columns(s) + right / SIDE + 1)
        }
        wake()
    }
    private fun clear() { tiles.forEach { it.image?.close() }; tiles = emptyList(); shown = null }

    /** [k]: pixels of the view for each one of the desktop. */
    fun draw(c: Canvas, left: Float, top: Float, k: Float) {
        val s: RfbScreen; val new: BitSet
        synchronized(this) { s = screen ?: return; new = changed.clone() as BitSet; changed.clear() }
        if (s !== shown) { clear(); tiles = (0 until s.height step SIDE).flatMap { y -> (0 until s.width step SIDE).map { x -> Tile(x, y, minOf(SIDE, s.width - x), minOf(SIDE, s.height - y)) } }; shown = s }
        val how: SamplingMode = when { k == 1f -> SamplingMode.DEFAULT; k > .5f -> SamplingMode.LINEAR; else -> FilterMipmap(FilterMode.LINEAR, MipmapMode.LINEAR) }
        tiles.forEachIndexed { i, t ->
            if (new[i] || t.image == null) { t.image?.close(); t.image = copy(s, t); copies++ }
            c.drawImageRect(t.image!!, Rect.makeWH(t.w.toFloat(), t.h.toFloat()), Rect.makeLTRB(left + t.x * k, top + t.y * k, left + (t.x + t.w) * k, top + (t.y + t.h) * k), how, paint, true)
        }
    }
    private fun copy(s: RfbScreen, t: Tile): Image {
        val to = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
        for (y in t.y until t.y + t.h) to.put(s.pixels, y * s.width + t.x, t.w)
        return Image.makeRaster(pixels(t.w, t.h, ColorAlphaType.OPAQUE), bytes, t.w * 4)
    }
    private companion object { const val SIDE = 256 }
}

/** The pixels of a JPEG picture, or null when it is anything else or has another size. The size is read before anything is decoded. */
internal fun desktopJpeg(b: ByteArray, w: Int, h: Int): IntArray? = runCatching {
    Data.makeFromBytes(b).use { d -> Codec.makeFromData(d).use { c ->
        if (c.encodedImageFormat != EncodedImageFormat.JPEG || c.width != w || c.height != h) return null
        Bitmap().use { p ->
            val info = pixels(w, h, ColorAlphaType.OPAQUE); p.allocPixels(info); c.readPixels(p)
            val out = IntArray(w * h); ByteBuffer.wrap(p.readPixels(info, w * 4)!!).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(out); out
        }
    } }
}.getOrNull()
