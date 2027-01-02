package com.picad.netssh

import org.junit.Assume.assumeTrue
import java.awt.Color
import java.awt.GradientPaint
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal fun jpegForTest(b: ByteArray, w: Int, h: Int): IntArray? = ImageIO.read(ByteArrayInputStream(b))?.takeIf { it.width == w && it.height == h }?.let { it.getRGB(0, 0, w, h, null, 0, w) }

/** The desktop through a real SSH connection. */
class RemoteDesktopTest : SshTestBase() {
    internal class View(val seen: Seen = Seen()) : DesktopSession.Screen, RfbEvents by seen {
        val end = LinkedBlockingQueue<String>(); @Volatile var ms = -1
        override fun login(wantsUser: Boolean): RfbLogin = error("the session asks")
        override fun ended(problem: String?) { end += problem ?: "closed" }
        override fun delay(ms: Int) { this.ms = ms }
        fun ending(): String = end.poll(20, TimeUnit.SECONDS) ?: error("never ended")
    }
    private fun desktop(h: Host, port: Int?, v: View, first: Int? = null, ask: (DesktopAsk) -> RfbLogin = { RfbLogin("", "") }): DesktopSession {
        val link = SshLink(h); return DesktopSession(port, link, { link.connect() }, ask, v, ::jpegForTest, first).also { s -> AutoCloseable { s.close() }.andClose() }
    }
    private fun vnc(serve: (Int, FakeVnc) -> Unit): Int {
        val ss = ServerSocket(0, 5, InetAddress.getByName("localhost")).andClose()
        thread(isDaemon = true) { runCatching { var n = 0; while (true) { val s = ss.accept(); val i = n++; thread(isDaemon = true) { runCatching { FakeVnc(s).use { serve(i, it) } } } } } }
        return ss.localPort
    }

    @Test fun showsAndControls() {
        val got = LinkedBlockingQueue<List<Int>>(); val h = saved(server().host()); val v = View()
        val s = desktop(h, vnc { _, f -> f.noPassword(); f.init(); f.raw(0, 0, 10, 10, RED); while (true) got += f.next() }, v)
        s.start(); until("picture") { v.seen.updates == 1 }; assertEquals(RED, v.seen.at(9, 9)); assertEquals(false, s.control); until("delay") { v.ms >= 0 }
        s.client!!.key(97, true); s.control = true; s.client!!.key(98, true)
        assertEquals(98, got.poll(5, TimeUnit.SECONDS)!!.last(), "nothing was sent before control")
        s.close(); assertEquals("closed", v.ending())
    }
    @Test fun asksAgainAfterAWrongPassword() {
        val asked = mutableListOf<Boolean>(); val v = View()
        val port = vnc { i, f -> f.hello(); f.out.write(short(1, 2)); f.inp.read(); f.out.write(ByteArray(16)); f.inp.readFully(ByteArray(16)); if (i == 0) { f.out.writeInt(1); f.out.writeInt(3); f.out.writeBytes("bad") } else { f.out.writeInt(0); f.init(); f.raw(0, 0, 1, 1, BLUE); f.next() } }
        desktop(saved(server().host()), port, v) { a -> asked += a.refused; assertEquals(port to false, a.port to a.wantsUser); RfbLogin("", "x") }.start()
        until("picture") { v.seen.updates == 1 }; assertEquals(listOf(false, true), asked)
    }
    @Test fun saysWhatIsWrong() {
        val h = saved(server().host()); val none = freePort(); val v = View(); desktop(h, none, v).start(); assertEquals("No desktop is shared on this server. Nothing answers on its port $none.", v.ending())
        val gone = View(); desktop(h, vnc { _, f -> f.noPassword(); f.init() }, gone).start(); assertEquals("The desktop connection was closed by the server.", gone.ending())
        val cancelled = View(); desktop(h, vnc { _, f -> f.hello(); f.out.write(short(1, 2)); f.inp.read(); f.out.write(ByteArray(16)); f.inp.read() }, cancelled) { throw SignInCancelled() }.start(); assertEquals("You cancelled the sign-in.", cancelled.ending())
        val closed = View(); desktop(h, vnc { _, f -> f.inp.read() }, closed).run { start(); Thread.sleep(500); close() }; assertEquals("closed", closed.ending())
    }
    /** What answers first isn't always the desktop. */
    @Test fun looksFurther() {
        val h = saved(server().host()); val good = vnc { _, f -> f.noPassword(); f.init(); f.raw(0, 0, 1, 1, RED); f.next() }; val v = View()
        desktop(h, null, v, first = good).start(); until("the remembered port is tried first") { v.seen.updates == 1 }
        val web = vnc { _, f -> f.out.writeBytes("HTTP/1.1 400 Bad\r\n\r\n"); f.inp.read() }; val w = View(); desktop(h, web, w).start(); assertTrue("VNC server" in w.ending(), "a port that was chosen says what is wrong")
        val calls = java.util.concurrent.atomic.AtomicInteger(); val silent = vnc { _, f -> calls.incrementAndGet(); f.inp.read() }; val q = View(); val t = System.nanoTime()
        desktop(h, silent, q).start(); val end = q.ending(); assertTrue(System.nanoTime() - t in 9_000_000_000..19_000_000_000, end); assertEquals(1, calls.get())
    }
    /** x11vnc -accept asks the person at the desktop before it says which sign-ins it has. */
    @Test fun waitsUntilSomeoneAllowsIt() {
        val v = View(); desktop(saved(server().host()), vnc { _, f -> f.out.writeBytes("RFB 003.008\n"); Thread.sleep(16_500); f.inp.readFully(ByteArray(12)); f.out.write(byteArrayOf(1, 1)); f.inp.read(); f.out.writeInt(0); f.init(); f.raw(0, 0, 1, 1, RED); f.next() }, v).start()
        until("picture", 25_000) { v.seen.updates == 1 }
    }
    /** An answer after the desktop has hung up is used for the next call, but only by the same kind of sign-in. */
    @Test fun aLateAnswerIsKept() {
        fun password(f: FakeVnc) { f.hello(); f.out.write(short(1, 2)); f.inp.read(); f.out.write(ByteArray(16)) }
        val v = View(); var n = 0; val port = vnc { i, f -> password(f); if (i > 0) { f.inp.readFully(ByteArray(16)); f.out.writeInt(0); f.init(); f.raw(0, 0, 1, 1, RED); f.next() } }
        desktop(saved(server().host()), port, v) { n++; Thread.sleep(5_500); RfbLogin("", "x") }.start(); until("picture", 20_000) { v.seen.updates == 1 }; assertEquals(1, n)
    }
    @Test fun aLoginFitsOnePortAndKind() {
        val l = DesktopLogin(5901, false, RfbLogin("", "a\nb")); assertEquals("5901\nvnc\n\na\nb", l.text)
        DesktopLogin.of(l.text)!!.let { assertEquals(listOf<Any>(5901, false, "", "a\nb"), listOf(it.port, it.wantsUser, it.login.user, it.login.password)) }
        assertEquals("me", DesktopLogin.of("5900\nmac\nme\npw")!!.login.user); for (bad in listOf(null, "", "\nright", "x\nvnc\n\na", "5900\nother\n\na")) assertNull(DesktopLogin.of(bad))
        assertTrue(l.fits(DesktopAsk(5901, false, false))); assertTrue(!l.fits(DesktopAsk(5900, false, false))); assertTrue(!l.fits(DesktopAsk(5901, true, false)))
    }
    @Test fun noticesAnOpenPort() {
        val open = vnc { _, f -> f.out.writeBytes("RFB 003.008\n"); f.inp.read() }; val other = vnc { _, f -> f.out.writeBytes("SSH-2.0-x\r\n"); f.inp.read() }
        assertTrue(desktopIsExposed("127.0.0.1", listOf(freePort(), open)) { true }); assertEquals(false, desktopIsExposed("127.0.0.1", listOf(other)) { true })
        assertEquals(false, desktopIsExposed("127.0.0.1", listOf(open)), "a server at home isn't on the internet"); assertEquals(false, desktopIsExposed("no.such.name.invalid"))
    }

    // ---- Real VNC servers. Runs only with NETSSH_VNC=1, on a Linux computer with tigervnc-standalone-server, x11vnc, xvfb, x11-apps, xdotool, xterm and xclip ----

    private class Desk(val display: Int, val port: Int, val dir: File, val running: MutableList<Process>) : Closeable {
        fun run(vararg c: String, input: String? = null): String { val p = start(*c); if (input != null) p.outputStream.write(input.toByteArray()); p.outputStream.close(); return p.inputStream.bufferedReader().readText().also { p.waitFor(10, TimeUnit.SECONDS) } }
        fun start(vararg c: String): Process = ProcessBuilder(*c).directory(dir).redirectError(File(dir, "log")).apply { environment()["DISPLAY"] = ":$display" }.start()
        /** What is really on the screen. */
        fun picture(w: Int, h: Int): IntArray {
            val f = File(dir, "shot"); run("xwd", "-root", "-silent", "-out", f.path); val b = java.nio.ByteBuffer.wrap(f.readBytes())
            val head = b.getInt(0); val colors = b.getInt(76); val line = b.getInt(48); b.order(java.nio.ByteOrder.LITTLE_ENDIAN)
            return IntArray(w * h) { b.getInt(head + colors * 12 + it / w * line + it % w * 4) or 0xff000000.toInt() }
        }
        override fun close() = running.asReversed().forEach { it.destroy(); it.waitFor() }
    }
    private fun desk(tiger: Boolean, vararg extra: String): Desk {
        assumeTrue("NETSSH_VNC not set", System.getenv("NETSSH_VNC") != null)
        val n = 40 + (System.nanoTime() % 900).toInt(); val port = freePort(); val dir = Files.createTempDirectory("vnc").toFile(); val d = Desk(n, port, dir, mutableListOf())
        if (tiger) d.running += d.start("Xtigervnc", ":$n", "-rfbport", "$port", "-localhost", "-geometry", "1280x800", "-depth", "24", *extra.ifEmpty { arrayOf("-SecurityTypes", "None") })
        else { d.running += d.start("Xvfb", ":$n", "-screen", "0", "1280x800x24"); until("display") { File("/tmp/.X11-unix/X$n").exists() }; Thread.sleep(500); d.running += d.start("x11vnc", "-display", ":$n", "-localhost", "-rfbport", "$port", "-forever", "-shared", "-noxdamage", *extra.ifEmpty { arrayOf("-nopw") }) }
        until("VNC") { runCatching { Socket("127.0.0.1", port).close() }.isSuccess }
        return d.andClose()
    }

    private fun check(tiger: Boolean) {
        val d = desk(tiger); val h = saved(server().host())
        // A picture like a photo, text and plain areas
        val img = BufferedImage(600, 400, BufferedImage.TYPE_INT_RGB); img.createGraphics().run { paint = GradientPaint(0f, 0f, Color.ORANGE, 600f, 400f, Color.BLUE); fillRect(0, 0, 600, 400); for (i in 0..60) { color = Color(i * 4, 255 - i * 4, 128, 90); fillOval(i * 13 % 560, i * 29 % 380, 60, 50) } }
        val ppm = File(d.dir, "p.ppm"); ppm.outputStream().use { o -> o.write("P6 600 400 255\n".toByteArray()); for (y in 0 until 400) for (x in 0 until 600) img.getRGB(x, y).let { o.write(it shr 16); o.write(it shr 8); o.write(it) } }
        File(d.dir, "show.py").writeText("import tkinter as t\nr=t.Tk();r.overrideredirect(1);r.geometry('600x400+640+20')\ni=t.PhotoImage(file='${ppm.path}');t.Label(r,image=i,bd=0).pack();r.mainloop()\n")
        d.running += d.start(File("/usr/bin/python3.12").takeIf { it.exists() }?.path ?: "python3", "show.py"); d.running += d.start("xterm", "-geometry", "80x30+10+10", "-e", "ls --color=always -la /etc; cat > typed")
        Thread.sleep(2_500)
        for ((what, formats) in listOf("tight" to listOf(7, 1, 0), "zrle" to listOf(16, 1, 0), "raw" to listOf(0))) {
            val v = View(); val link = SshLink(h); val ch = link.connect().newDirectConnection("localhost", d.port); var end: Throwable? = null
            val c = RfbClient(ch.inputStream, ch.outputStream, v, ::jpegForTest, formats); thread(isDaemon = true) { try { c.run() } catch (e: Throwable) { end = e } }
            until("$what: ${end?.message}") { v.seen.updates > 0 || end != null }; Thread.sleep(1_500); assertNull(end, what)
            val real = d.picture(1280, 800); val got = v.seen.screen!!.pixels.clone(); var worst = 0; var sum = 0L
            for (i in real.indices) for (s in listOf(0, 8, 16)) { val e = kotlin.math.abs((real[i] shr s and 255) - (got[i] shr s and 255)); sum += e; worst = maxOf(worst, e) }
            println("$what ${if (tiger) "TigerVNC" else "x11vnc"}: average error ${sum / (real.size * 3.0)}, worst $worst")
            BufferedImage(1280, 800, BufferedImage.TYPE_INT_RGB).also { it.setRGB(0, 0, 1280, 800, got, 0, 1280) }.let { p -> System.getenv("NETSSH_SHOTS")?.let { ImageIO.write(p, "png", File(it, "$what-$tiger.png")) } }
            if (what == "tight") assertTrue(sum / (real.size * 3.0) < 2) else assertTrue(worst <= 0, what)
            c.close(); link.close()
        }
        // View only, then control
        val v = View(); val s = desktop(h, d.port, v); s.start(); until("picture") { v.seen.updates > 0 }; val c = s.client!!
        val before = d.run("xdotool", "getmouselocation"); c.pointer(300, 200, 1); c.type("no"); Thread.sleep(500); assertEquals(before, d.run("xdotool", "getmouselocation"))
        s.control = true; c.pointer(300, 200, 0); c.pointer(300, 200, 1); c.pointer(300, 200, 0); until("the mouse moved") { "x:300 y:200" in d.run("xdotool", "getmouselocation") }
        Thread.sleep(300); c.type("Hello, World! ~{[é€]}\n"); val typed = File(d.dir, "typed"); until("typing") { typed.length() > 5 }; println("typed: " + typed.readText())
        c.press('d'.code, listOf(RfbKeys.CTRL)); Thread.sleep(300)
        if (!tiger) until("x11vnc is ready for text, up to 45 seconds after its start", 60_000) { "created selwin" in File(d.dir, "log").readText() }
        c.sendClipboard("ދިވެހި first"); c.sendClipboard("from the phone")
        fun clip(): String { val p = d.start("xclip", "-o", "-selection", "clipboard"); if (!p.waitFor(3, TimeUnit.SECONDS)) p.destroy(); return p.inputStream.bufferedReader().readText() }
        until("the desktop has the text") { clip() == "from the phone" }
        v.seen.texts.clear(); d.running += d.start("xclip", "-loops", "0", "-quiet", "-selection", "clipboard").also { it.outputStream.use { o -> o.write("from the desktop".toByteArray()) } }
        until("the text from the desktop") { v.seen.texts.poll() == "from the desktop" }
    }
    @Test fun realTigerVnc() = check(true)
    @Test fun realX11vnc() = check(false)
    @Test fun realPasswords() {
        assumeTrue("NETSSH_VNC not set", System.getenv("NETSSH_VNC") != null)
        val f = File.createTempFile("vncpw", ""); ProcessBuilder("sh", "-c", "echo right123 | tigervncpasswd -f > ${f.path} || x11vnc -storepasswd right123 ${f.path}").start().waitFor()
        val h = saved(server().host())
        for (d in listOf(desk(true, "-SecurityTypes", "VncAuth", "-PasswordFile", f.path), desk(false, "-passwd", "right123"))) {
            val v = View(); var n = 0; desktop(h, d.port, v) { RfbLogin("", if (n++ == 0) "wrong" else "right123") }.start(); until("signed in") { v.seen.screen != null }; assertEquals(2, n)
        }
    }

    @Test fun fingers() {
        fun p(vararg xy: Int) = xy.toList().chunked(2).map { DesktopFingers.At(it[0].toFloat(), it[1].toFloat()) }
        /** Plays (time, places of the fingers) and gives what comes out. */
        fun DesktopFingers.play(vararg steps: Pair<Int, List<DesktopFingers.At>>) = steps.flatMap { touch(it.second, it.first.toLong()) }
        val tap = arrayOf(1000 to p(50, 50), 1050 to p(52, 50), 1100 to p()); val left = DesktopFingers.Button(1); val right = DesktopFingers.Button(4); val up = DesktopFingers.Button(0)
        val f = DesktopFingers(); f.control = true
        assertEquals(listOf(left), f.play(*tap)); assertEquals(1350L, f.deadline); assertEquals(emptyList(), f.tick(1200)); assertEquals(listOf(up), f.tick(1350)); assertEquals(emptyList(), f.tick(9000))
        assertEquals(listOf(left, up, left, up), f.play(*tap, 1200 to p(50, 50), 1250 to p()), "two taps are a double-click"); assertNull(f.deadline)
        assertEquals(listOf(left, DesktopFingers.Move(20f, 0f), DesktopFingers.Move(10f, 5f), up), f.play(*tap, 1200 to p(50, 50), 1300 to p(70, 50), 1900 to p(80, 55), 2500 to p()), "tap twice, hold and slide drags without letting go")
        assertEquals(listOf(left, up), f.play(*tap, 1200 to p(50, 50), 2500 to p()), "a long second tap lets go")
        assertEquals(listOf(left, up, DesktopFingers.Move(40f, 0f)), f.play(*tap, 3000 to p(50, 50), 3100 to p(90, 50), 3200 to p()), "moving later isn't a drag")
        assertEquals(listOf(right, up), f.play(1000 to p(50, 50), 1020 to p(50, 50, 90, 50), 1100 to p(50, 50), 1120 to p()), "a two-finger tap is a right-click")
        assertEquals(emptyList(), f.play(1000 to p(50, 50), 2000 to p()), "a long press does nothing")
        assertEquals(List(2) { DesktopFingers.Scroll(0, 1) }, f.play(1000 to p(50, 90, 90, 90), 1100 to p(50, 60, 90, 60), 1200 to p(50, 40, 90, 40), 1300 to p(50, 41), 1400 to p(0, 0), 1500 to p()), "two fingers scroll, and lifting one moves nothing")
        assertEquals(listOf(DesktopFingers.Zoom(2f, 120f, 50f), DesktopFingers.Pan(0f, 0f)), f.play(1000 to p(100, 50, 140, 50), 1100 to p(80, 50, 160, 50), 1200 to p()), "a pinch zooms")
        assertEquals(listOf(left, up, left, up), f.play(*tap, 1200 to p(200, 50), 1250 to p()), "on the trackpad the place doesn't matter")
        f.trackpad = false
        assertEquals(listOf(DesktopFingers.Point(50f, 50f), left, up, DesktopFingers.Point(200f, 50f), left), f.play(*tap, 1200 to p(200, 50), 1250 to p()), "two taps in two places are two clicks"); assertEquals(listOf(up), f.cancel())
        assertEquals(listOf(DesktopFingers.Point(50f, 50f), left), f.play(*tap), "without the trackpad a tap clicks there"); assertEquals(listOf(up), f.cancel(), "a lost touch lets go"); assertEquals(emptyList(), f.cancel())
        assertEquals(listOf(DesktopFingers.Pan(20f, 10f)), f.play(5000 to p(50, 50), 5100 to p(70, 60), 5200 to p()), "without the trackpad a finger moves the desktop")
        assertEquals(listOf(DesktopFingers.Point(50f, 50f), left, DesktopFingers.Point(70f, 50f), up), f.play(*tap, 1200 to p(50, 50), 1300 to p(70, 50), 1900 to p()), "and it drags too")
        val v = DesktopFingers()
        assertEquals(emptyList(), v.play(*tap), "view only: no clicks"); assertEquals(listOf(DesktopFingers.Pan(20f, 10f)), v.play(5000 to p(50, 50), 5100 to p(70, 60), 5200 to p()))
        assertEquals(listOf(DesktopFingers.Zoom(1f, 80f, 50f), DesktopFingers.Pan(10f, 0f)), v.play(6000 to p(50, 50, 90, 50), 6100 to p(60, 50, 100, 50), 6200 to p()))
    }

    @Test fun publicAddresses() {
        for (a in listOf("8.8.8.8", "100.63.0.1", "100.128.0.1", "172.32.0.1", "2001:db8::1")) assertTrue(isPublicAddress(java.net.InetAddress.getByName(a)), a)
        for (a in listOf("10.1.2.3", "192.168.1.1", "172.16.0.1", "127.0.0.1", "169.254.1.1", "0.0.0.0", "100.64.0.1", "100.100.0.1", "::1", "fe80::1", "fd7a:115c:a1e0::1")) assertTrue(!isPublicAddress(java.net.InetAddress.getByName(a)), a)
    }
}
