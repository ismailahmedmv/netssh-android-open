package com.picad.netssh

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.concurrent.CompletableFuture
import kotlin.concurrent.thread

// One open remote desktop: its connection, its settings and its questions. The screen is in DesktopScreen.kt and the picture in DesktopSurface.kt.
// It opens as view only unless the host says otherwise. The rule that nothing is sent then is in RfbClient, not here.

/** The question for the desktop's own password. [from]: what asks. */
class DesktopQuestion(val from: DesktopAsk, val user: String, internal val answer: CompletableFuture<DesktopAnswer?>)
class DesktopAnswer(val login: RfbLogin, val remember: Boolean)

/** The latest picture and what changed in it, handed from the connection's thread to the screen. */
class DesktopFrames {
    private var screen: RfbScreen? = null; private val changed = Rect()
    /** Called on the connection's thread when there is something new to draw. */
    @Volatile var wake: (() -> Unit)? = null

    fun put(s: RfbScreen?) { synchronized(this) { screen = s; all() }; wake?.invoke() }
    fun touch(x: Int, y: Int, w: Int, h: Int) { synchronized(this) { changed.union(x, y, x + w, y + h) }; wake?.invoke() }
    /** For a new view, which has drawn nothing yet. */
    fun all() = synchronized(this) { changed.set(0, 0, screen?.width ?: 0, screen?.height ?: 0) }
    /** Copies what is new into [to], and gives the screen. */
    fun take(to: Rect): RfbScreen? = synchronized(this) { to.set(changed); changed.setEmpty(); screen }
}

/** Use it on the main thread. */
class DesktopModel(host: Host) {
    enum class State { CONNECTING, OPEN, ENDED }
    var host by mutableStateOf(host); private set
    var state by mutableStateOf(State.CONNECTING); private set
    /** Why it isn't open, when the state is ENDED. */
    var problem by mutableStateOf(""); private set
    var control by mutableStateOf(false); private set
    /** Whether the desktop has shown since the page was opened. */
    var seen by mutableStateOf(false); private set
    var delay by mutableStateOf<Int?>(null); private set
    var question by mutableStateOf<DesktopQuestion?>(null); private set
    /** No desktop answers on this server, so NET SSH can offer to set one up. */
    var nothing by mutableStateOf(false); private set
    /** The port that the setup found. Only until the page closes. */
    var foundPort: Int? = null; set(p) { field = p; foundFor = Vault.host(host.id)?.desktopPortNumber }
    private var foundFor: Int? = null
    /** The desktop can be reached without SSH. */
    var exposed by mutableStateOf(false)
    /** Ctrl, Alt and Super wait here for the next key. */
    val armed = mutableStateListOf<Int>()
    var trackpad by mutableStateOf(true)
    /** Text that was copied on the desktop. It only goes to this phone's clipboard when the user asks. */
    var copied by mutableStateOf<String?>(null); private set
    private var chosen by mutableStateOf(RfbQuality.AUTO)
    var quality: RfbQuality
        get() = chosen
        set(q) { chosen = q; session?.quality = q }

    val frames = DesktopFrames()
    var surface: DesktopSurface? = null
    val client: RfbClient? get() = session?.client
    /** Whether the user's input goes to the desktop. */
    val ready get() = control && state == State.OPEN

    /** Something short to read, for a moment. */
    var note by mutableStateOf<String?>(null)
    private var backAt = 0L

    private val passwords = passwordAsker()
    private var session: DesktopSession? = null
    private var relay: Relay? = null
    /** The last login that was tried, and the one that worked. In memory only; "Remember it" also saves it, encrypted like the others. */
    private var tried: DesktopAnswer? = null; private var asked: DesktopAsk? = null; private var typed: DesktopLogin? = null
    /** Where [typed] worked. Another server never gets it. */
    private var typedAt: List<Any?> = emptyList()
    private fun place(h: Host) = listOf(h.hostname, h.port, h.jumpHostId)
    private var watching = true
    private var wantedLogin = false; @Volatile private var closed = false; private var checkedPorts = false
    private var returnedAt = 0L

    fun start() {
        if (session != null || closed) return
        val h = Vault.host(host.id) ?: host; host = h
        if (typedAt != place(h)) typed = null
        if (foundPort != null && foundFor != h.desktopPortNumber) foundPort = null   // the host's own port was edited
        state = State.CONNECTING; nothing = false; delay = null; armed.clear(); wantedLogin = false; tried = null; control = h.desktopViewOnly == false
        val link = SshLink(h); val r = Relay(); relay = r
        val s = DesktopSession(foundPort ?: h.desktopPortNumber, link, { r.connect(link) }, r::ask, r, ::desktopJpeg, (typed ?: saved)?.port)
        session = s; quality = RfbQuality.of(h.desktopQuality); s.control = control; s.watching = watching
        s.start()
    }
    fun reconnect() { if (state == State.ENDED) start() }

    /** It can't be used after this. */
    fun close() {
        if (closed) return
        closed = true
        reply(null); passwords.forget()
        relay?.asking?.interrupt()   // takes back a question that is on the screen
        session?.close(); session = null; relay = null
        frames.put(null)
        if (Sessions.desktop.value === this) Sessions.desktop.value = null
    }

    fun changeControl(on: Boolean) {
        letGo(); armed.clear(); control = on; session?.control = on
        surface?.controlChanged()
    }
    /** Nothing may stay down when the user leaves. */
    fun letGo() { surface?.forget(); client?.release() }
    /** A swipe from the edge can be meant for the picture, so in control it takes two. */
    fun back() {
        val now = SystemClock.elapsedRealtime()
        if (!ready || backAt != 0L && now - backAt < 3_000) close() else { backAt = now; note = "Swipe back again to close the desktop" }
    }

    fun press(sym: Int) { client?.press(sym, armed.toList()); armed.clear() }
    fun arm(sym: Int) { if (!armed.remove(sym)) armed += sym }
    fun type(text: String) { if (armed.isEmpty()) client?.type(text) else text.codePoints().forEach { press(RfbKeys.of(it)) } }

    fun reply(a: DesktopAnswer?) { if (a != null) tried = a; question?.answer?.complete(a); question = null }
    private val saved get() = Secrets.get(host.desktopAccount).let(DesktopLogin::of)

    // ---- Leaving the app ----
    /** [hidden]: nobody can see it now, so no pictures are needed. */
    fun away(hidden: Boolean) { letGo(); if (hidden) { client?.forget(); watch(false) } }
    fun watch(on: Boolean) { watching = on; session?.watching = on }
    /** Android pauses the app in the background, so the connection may be gone. Connects again when nothing has to be asked. */
    fun returned() { returnedAt = SystemClock.elapsedRealtime(); if (state == State.ENDED) again() }
    private fun again(): Boolean {
        if (returnedAt == 0L || SystemClock.elapsedRealtime() - returnedAt > 60_000 || !seen) return false
        if (!passwords.ready(Vault.host(host.id) ?: host) || wantedLogin && typed == null && saved == null) return false
        returnedAt = 0L; start()   // once
        return true
    }

    // ---- From the connection ----
    /** Hands everything to the main thread in order, and drops what an earlier connection still says. */
    private inner class Relay : DesktopSession.Screen {
        /** The thread that may be waiting for an answer. */
        @Volatile var asking: Thread? = null
        private fun main(f: () -> Unit) { handler.post { if (relay === this) f() } }

        fun connect(link: SshLink) = waiting { link.connect(passwords) }
        private fun <T> waiting(f: () -> T): T {
            asking = Thread.currentThread()
            try { if (closed) throw SignInCancelled(); return f() } catch (e: SignInCancelled) { main(::close); throw e } finally { asking = null }
        }
        fun ask(from: DesktopAsk): RfbLogin = waiting {
            val a = CompletableFuture<DesktopAnswer?>()
            main { login(from, a) }
            try { a.get() } catch (_: InterruptedException) { null }?.login ?: throw SignInCancelled()
        }
        override fun opened(screen: RfbScreen, name: String) = main { frames.put(screen); shows() }
        override fun updated(x: Int, y: Int, w: Int, h: Int) = frames.touch(x, y, w, h)
        override fun cursor(c: RfbCursor) = main { surface?.cursor = c; cursor = c }
        override fun pointer(x: Int, y: Int) = main { pointer = x to y; surface?.serverPointer() }
        override fun clipboard(text: String) = main { copied = text }
        override fun delay(ms: Int) = main { delay = ms }
        override fun ended(problem: String?) = main { over(problem) }
    }
    /** What the server said last, for a view that is made later. */
    var cursor: RfbCursor? = null; private set
    var pointer: Pair<Int, Int>? = null; private set

    private fun login(from: DesktopAsk, a: CompletableFuture<DesktopAnswer?>) {
        wantedLogin = true; asked = from
        val known = if (from.refused) null else listOfNotNull(typed, saved).firstOrNull { it.fits(from) }?.login
        if (known != null) { tried = DesktopAnswer(known, false); a.complete(tried); return }
        val user = tried?.login?.user?.ifEmpty { null } ?: saved?.login?.user?.ifEmpty { null } ?: host.username.ifBlank { Vault.identity(host.identityId)?.username ?: "" }
        question = DesktopQuestion(from, user, a)
    }
    private fun shows() {
        seen = true
        if (state == State.OPEN) return   // only another size
        state = State.OPEN
        if (session?.own != null) DesktopSetupMemory.set(host, true)
        tried?.let { t ->
            val l = asked?.let { DesktopLogin(it.port, it.wantsUser, t.login) } ?: return@let
            typed = l; typedAt = place(host)
            if (t.remember && Vault.host(host.id) != null) Secrets.set(host.desktopAccount, l.text)
        }
        surface?.controlChanged(); checkPorts()
    }
    private fun over(why: String?) {
        letGo(); armed.clear(); reply(null)
        nothing = session?.nothing == true
        session = null; relay = null; state = State.ENDED; problem = why ?: "The desktop connection was closed."
        surface?.controlChanged()
        again()
    }
    /** Once for each time the desktop is opened. Behind a jump host there is nothing to reach from here. */
    private fun checkPorts() {
        if (checkedPorts || !host.jumpHostId.isNullOrBlank()) return
        checkedPorts = true; val name = host.hostname; val ports = host.desktopPortNumber?.let(::listOf) ?: DESKTOP_PORTS
        thread(name = "desktop-ports", isDaemon = true) { if (desktopIsExposed(name, ports)) handler.post { exposed = true } }
    }
}

private val handler = Handler(Looper.getMainLooper())

/** The pixels of a JPEG picture, or null when it is anything else or has another size. The size is read before anything is decoded. */
internal fun desktopJpeg(b: ByteArray, w: Int, h: Int): IntArray? {
    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(b, 0, b.size, o)
    if (o.outMimeType != "image/jpeg" || o.outWidth != w || o.outHeight != h) return null
    val p = BitmapFactory.decodeByteArray(b, 0, b.size, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888; inScaled = false }) ?: return null
    return IntArray(w * h).also { p.getPixels(it, 0, w, 0, 0, w, h); p.recycle() }
}
