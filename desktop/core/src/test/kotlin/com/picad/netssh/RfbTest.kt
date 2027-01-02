package com.picad.netssh

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.Random
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.Deflater
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal const val RED = 0xffff0000.toInt(); internal const val BLUE = 0xff0000ff.toInt()

/** Remembers what the connection said. */
internal class Seen(private val login: () -> RfbLogin = { RfbLogin("", "") }) : RfbEvents {
    @Volatile var screen: RfbScreen? = null; @Volatile var name = ""; @Volatile var updates = 0; @Volatile var cursor: RfbCursor? = null; @Volatile var pointer: Pair<Int, Int>? = null
    @Volatile var wantedUser: Boolean? = null
    val texts = LinkedBlockingQueue<String>(); @Volatile var bells = 0
    override fun login(wantsUser: Boolean) = login().also { wantedUser = wantsUser }
    override fun opened(screen: RfbScreen, name: String) { this.screen = screen; this.name = name }
    override fun updated(x: Int, y: Int, w: Int, h: Int) { updates++ }
    override fun cursor(c: RfbCursor) { cursor = c }
    override fun pointer(x: Int, y: Int) { pointer = x to y }
    override fun clipboard(text: String) { texts += text }
    override fun bell() { bells++ }
    fun at(x: Int, y: Int) = screen!!.let { it.pixels[y * it.width + x] }
}

/** The server's side of one connection, written by hand in each test. */
internal class FakeVnc(val s: Socket) : AutoCloseable {
    val inp = DataInputStream(s.getInputStream()); val out = DataOutputStream(s.getOutputStream())
    fun hello(version: String = "003.008") { out.writeBytes("RFB $version\n"); val b = ByteArray(12); inp.readFully(b) }
    fun noPassword() { hello(); out.write(byteArrayOf(1, 1)); assertEquals(1, inp.read()); out.writeInt(0) }
    fun init(w: Int = 100, h: Int = 80, name: String = "test") {
        assertEquals(1, inp.read(), "shared"); out.writeShort(w); out.writeShort(h); out.write(ByteArray(16)); out.writeInt(name.length); out.writeBytes(name)
        assertEquals(0, inp.read()); inp.skipBytes(19); assertEquals(2, inp.read()); inp.read(); repeat(inp.readUnsignedShort()) { inp.readInt() }
    }
    fun rect(x: Int, y: Int, w: Int, h: Int, enc: Int, body: ByteArray = ByteArray(0)) { for (v in listOf(x, y, w, h)) out.writeShort(v); out.writeInt(enc); out.write(body) }
    fun update(n: Int) { out.write(byteArrayOf(0, 0)); out.writeShort(n) }
    fun raw(x: Int, y: Int, w: Int, h: Int, color: Int) { update(1); rect(x, y, w, h, 0, bytes { repeat(w * h) { writeInt(Integer.reverseBytes(color and 0xffffff)) } }) }
    /** The next message that isn't a request for a picture. */
    fun next(): List<Int> { while (true) { val t = inp.read(); val n = when (t) { 0 -> 19; 2 -> { inp.read(); val c = inp.readUnsignedShort(); inp.skipBytes(c * 4); continue }; 3 -> 9; 4 -> 7; 5 -> 5; 6 -> 7; 150 -> 9; else -> error("message $t") }
        val b = ByteArray(n).also { inp.readFully(it) }; if (t != 3) return listOf(t) + b.map { it.toInt() and 0xff } } }
    override fun close() = s.close()
}
internal fun bytes(f: DataOutputStream.() -> Unit): ByteArray = ByteArrayOutputStream().also { DataOutputStream(it).f() }.toByteArray()
internal class Zip { private val z = Deflater(); fun pack(b: ByteArray): ByteArray { z.setInput(b); val buf = ByteArray(b.size * 2 + 1000); return buf.copyOf(z.deflate(buf, 0, buf.size, Deflater.SYNC_FLUSH)) } }
internal fun short(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

class RfbTest {
    /** Runs a client against [server]. [use] gets it once the server's part is done. Returns how the client ended. */
    private fun talk(seen: Seen = Seen(), jpeg: (ByteArray, Int, Int) -> IntArray? = { _, _, _ -> null }, server: FakeVnc.(RfbClient) -> Unit): Throwable {
        ServerSocket(0).use { ss ->
            val a = Socket("127.0.0.1", ss.localPort); val b = ss.accept(); b.soTimeout = 10_000; a.soTimeout = 20_000
            val c = RfbClient(a.getInputStream(), a.getOutputStream(), seen, jpeg); var end: Throwable? = null; var bad: Throwable? = null
            val t = thread { try { c.run() } catch (e: Throwable) { end = e } finally { a.close() } }
            FakeVnc(b).use { f -> try { f.server(c) } catch (e: Throwable) { bad = e } }
            t.join(20_000); assertTrue(!t.isAlive, "the client ends"); bad?.let { throw it }
            return end!!
        }
    }

    @Test fun picturesInEveryFormat() {
        val seen = Seen(); val z = Zip(); val zr = Zip()
        val end = talk(seen, { b, w, h -> if (b.size == 3) IntArray(w * h) { BLUE } else null }) {
            noPassword(); init()
            raw(1, 2, 3, 4, RED); until("raw") { seen.updates == 1 }
            assertEquals(RED, seen.at(3, 5)); assertEquals(0xff000000.toInt(), seen.at(4, 5)); assertEquals("test", seen.name)
            update(1); rect(2, 3, 3, 4, 1, bytes { writeShort(1); writeShort(2) }); until("copy onto itself") { seen.updates == 2 }
            assertEquals(RED, seen.at(4, 6)); assertEquals(RED, seen.at(1, 2))
            // Tight: one colour, JPEG, plain, two colours, many colours, differences
            update(6)
            rect(10, 0, 5, 5, 7, short(0x80, 0, 0, 255)); rect(20, 0, 5, 5, 7, short(0x90, 3, 1, 2, 3))
            val plain = z.pack(ByteArray(5 * 5 * 3) { if (it % 3 == 0) -1 else 0 }); rect(30, 0, 5, 5, 7, short(0x00, plain.size) + plain)
            rect(40, 0, 9, 2, 7, short(0x40, 1, 1, 255, 0, 0, 0, 0, 255, 0x55, 0x80, 0xaa, 0x00))
            val many = ByteArray(16) { (it % 3).toByte() }.let { Zip().pack(it) }; rect(50, 0, 4, 4, 7, short(0x50 or 2, 1, 2, 255, 0, 0, 0, 0, 255, 0, 255, 0, many.size) + many)
            val diff = Zip().pack(bytes { for (i in 0 until 48) write(when { i < 3 -> 100; else -> 0 }) }); rect(60, 0, 4, 4, 7, short(0x60 or 4, 2, diff.size) + diff)
            // ZRLE: one colour, 3 colours packed, runs, runs of a palette
            fun zrle(b: ByteArray) = zr.pack(b).let { bytes { writeInt(it.size); write(it) } }
            update(4)
            rect(0, 20, 70, 1, 16, zrle(short(1, 0, 0, 255, 1, 255, 0, 0))); rect(0, 22, 5, 1, 16, zrle(short(3, 0, 0, 255, 255, 0, 0, 0, 255, 0, 0b00011000, 0b01000000)))
            rect(0, 24, 5, 2, 16, zrle(short(128, 0, 0, 255, 6, 255, 0, 0, 2))); rect(0, 27, 5, 1, 16, zrle(short(130, 0, 0, 255, 255, 0, 0, 0x80, 2, 1, 0x81, 0)))
            update(3); rect(2, 3, 9, 1, -239, ByteArray(36) { if (it % 4 == 2) -1 else 0 } + short(0x80, 0x80)); rect(7, 8, 0, 0, -232); rect(0, 0, 0, 0, -224)
            out.write(2); until("all") { seen.bells == 1 }
        }
        assertEquals("The desktop connection was closed by the server.", end.message)
        assertEquals(BLUE, seen.at(12, 4)); assertEquals(BLUE, seen.at(24, 4)); assertEquals(RED, seen.at(34, 4))
        assertEquals(listOf(RED, BLUE, RED), listOf(seen.at(40, 0), seen.at(41, 0), seen.at(40, 0))); assertEquals(BLUE, seen.at(48, 0)); assertEquals(BLUE, seen.at(40, 1))
        assertEquals(listOf(RED, BLUE, 0xff00ff00.toInt(), RED), (0..3).map { seen.at(50 + it, 0) }); assertEquals(0xff646464.toInt(), seen.at(63, 3))
        assertEquals(RED, seen.at(63, 20)); assertEquals(BLUE, seen.at(64, 20))
        assertEquals(listOf(RED, BLUE, 0xff00ff00.toInt(), RED, BLUE), (0..4).map { seen.at(it, 22) })
        assertEquals(RED, seen.at(1, 25)); assertEquals(BLUE, seen.at(2, 25)); assertEquals(listOf(RED, RED, RED, BLUE, BLUE), (0..4).map { seen.at(it, 27) })
        seen.cursor!!.let { assertEquals(listOf(9, 1, 2, 3, RED, 0, RED), listOf(it.width, it.height, it.hotX, it.hotY, it.pixels[0], it.pixels[1], it.pixels[8])) }
        assertEquals(7 to 8, seen.pointer)
    }

    @Test fun nothingIsSentWhileViewOnly() {
        talk { c ->
            noPassword(); init(); out.write(2); inp.skipBytes(0); Thread.sleep(200)
            c.pointer(5, 5, 1); c.key(97, true); c.scroll(1, 1, 3); c.type("no"); c.sendClipboard("secret"); assertEquals(false, c.control)
            c.control = true; c.key(98, true); assertEquals(listOf(4, 1, 0, 0, 0, 0, 0, 98), next())
            c.pointer(500, -5, 1); assertEquals(listOf(5, 1, 0, 99, 0, 0), next())
            // Losing the focus lets go too, without leaving control.
            c.release(); assertEquals(listOf(4, 0, 0, 0, 0, 0, 0, 98), next()); assertEquals(listOf(5, 0, 0, 99, 0, 0), next()); c.key(98, true); next(); c.pointer(500, -5, 1); next()
            // Back to view only lets go of what is still down, and nothing comes after it.
            c.control = false; assertEquals(listOf(4, 0, 0, 0, 0, 0, 0, 98), next()); assertEquals(listOf(5, 0, 0, 99, 0, 0), next())
            c.pointer(1, 1, 1); c.key(98, false); c.type("x"); c.sendClipboard("secret")
            c.control = true; c.type("€\n"); assertEquals(listOf(4, 1, 0, 0, 0x01, 0, 0x20, 0xac), next()); next(); assertEquals(listOf(4, 1, 0, 0, 0, 0, 0xff, 0x0d), next()); next()
            c.press(RfbKeys.DELETE, listOf(RfbKeys.CTRL, RfbKeys.ALT))
            assertEquals(listOf(1 to 0xe3, 1 to 0xe9, 1 to 0xff, 0 to 0xff, 0 to 0xe9, 0 to 0xe3), List(6) { next().let { it[1] to it.last() } })
            c.scroll(4, 6, 2, -1); assertEquals(listOf(0, 16, 0, 16, 0, 32, 0), List(7) { next()[1] })
            c.sendClipboard("hé"); assertEquals(listOf(6, 0, 0, 0, 0, 0, 0, 2), next()); assertEquals(listOf('h'.code, 0xe9), listOf(inp.read(), inp.read()))
        }
    }

    @Test fun clipboardWithEveryLetter() {
        val seen = Seen(); val text = "ދިވެހި €\n2"
        talk(seen) { c ->
            noPassword(); init(); c.control = true
            fun extended(flags: Int, body: ByteArray = ByteArray(0)) { out.write(short(3, 0, 0, 0)); out.writeInt(-(4 + body.size)); out.writeInt(flags); out.write(body) }
            fun answer(): Pair<Int, ByteArray> { val m = next(); assertEquals(6, m[0]); val n = -((m[4] shl 24) or (m[5] shl 16) or (m[6] shl 8) or m[7]); val flags = inp.readInt(); return flags to ByteArray(n - 4).also { inp.readFully(it) } }
            extended(0x1f000001, short(0, 16, 0, 0)); assertEquals(0x1f000001, answer().first)
            c.sendClipboard(text); assertEquals(0x08000001, answer().first); c.release()   // the offer stays when the app is left
            extended(0x02000001); val (f, b) = answer(); assertEquals(0x10000001, f)
            out.write(short(3, 0, 0, 0)); out.writeInt(-(4 + b.size)); out.writeInt(f); out.write(b)   // the same thing back
            assertEquals(text, seen.texts.poll(5, TimeUnit.SECONDS))
            extended(0x08000001); assertEquals(0x02000001, answer().first)
            c.control = false; extended(0x02000001)   // view only: the text isn't handed over any more
            out.write(short(3, 0, 0, 0, 0, 0, 0, 1, 0xe9)); assertEquals("é", seen.texts.poll(5, TimeUnit.SECONDS))
            // A server that can't be told that there is something: both messages, the old one first
            extended(0x17000001, short(0, 16, 0, 0)); answer(); c.control = true; c.sendClipboard("€"); assertEquals(listOf(6, 0, 0, 0, 0, 0, 0, 1), next()); assertEquals('?'.code, inp.read()); assertEquals(0x10000001, answer().first)
            c.key(97, true); assertEquals(4, next()[0]); c.close(); assertEquals(listOf(4, 0, 0, 0, 0, 0, 0, 97), next(), "closing lets go too")
        }
    }

    @Test fun newSizeAndServersThatSendOnTheirOwn() {
        val seen = Seen()
        talk(seen) {
            noPassword(); init(); out.write(150); assertEquals(listOf(150, 1, 0, 0, 0, 0, 0, 100, 0, 80), next())
            out.write(short(248, 0, 0, 0, 0x80, 0, 0, 1, 2, 7, 9)); assertEquals(248, inp.read()); assertContentEquals(short(0, 0, 0, 0, 0, 0, 1, 2, 7, 9), ByteArray(10).also { inp.readFully(it) })
            update(1); rect(0, 0, 200, 150, -223); assertEquals(listOf(150, 1, 0, 0, 0, 0, 0, 200, 0, 150), next())
            out.write(150)   // saying it again changes nothing
            raw(199, 149, 1, 1, RED); until("new size") { seen.updates == 1 }; assertEquals(RED, seen.at(199, 149))
            it.watching = false; assertEquals(listOf(150, 0), next().take(2), "no pictures while nobody looks"); it.watching = true; assertEquals(listOf(150, 1), next().take(2))
        }
    }

    /** A server that asks and never reads can't fill the memory, and what was typed before view only isn't sent after it. */
    @Test fun aStuckServer() {
        class Stuck : java.io.OutputStream() {
            val gate = java.util.concurrent.CountDownLatch(1); @Volatile var stuck = false; val got = ByteArrayOutputStream(); @Volatile var waits = false
            override fun write(b: Int) = write(byteArrayOf(b.toByte()))
            override fun write(b: ByteArray, off: Int, len: Int) { if (stuck) { waits = true; gate.await() }; synchronized(got) { got.write(b, off, len) } }
        }
        val start = bytes { writeBytes("RFB 003.008\n"); write(short(1, 1)); writeInt(0); writeShort(64); writeShort(48); write(ByteArray(16)); writeInt(0) }
        val feed = java.io.PipedOutputStream(); val inp = java.io.PipedInputStream(feed, 1 shl 16); val out = Stuck(); val seen = Seen(); var end: Throwable? = null
        val c = RfbClient(inp, out, seen, { _, _, _ -> null }); val t = thread { end = runCatching { c.run() }.exceptionOrNull() }
        feed.write(start); feed.write(2); feed.flush(); until("open") { seen.bells == 1 }; c.control = true; Thread.sleep(200); out.stuck = true
        c.key(97, true); until("stuck") { out.waits }; val before = synchronized(out.got) { out.got.size() }
        c.key(98, true); c.pointer(3, 4, 1); c.control = false; out.stuck = false; out.gate.countDown(); Thread.sleep(300)
        val sent = synchronized(out.got) { out.got.toByteArray() }.drop(before)
        assertTrue(listOf<Byte>(4, 1, 0, 0, 0, 0, 0, 98) !in sent.windowed(8), "a waiting key isn't pressed"); assertTrue(listOf<Byte>(5, 1, 0, 3, 0, 4) !in sent.windowed(6), "a waiting click isn't made")
        assertTrue(listOf<Byte>(4, 0, 0, 0, 0, 0, 0, 97) in sent.windowed(8), "the key that is down is let go")
        // Now it keeps asking and never reads
        val s2 = Stuck(); val ping = short(248, 0, 0, 0, 0x80, 0, 0, 0, 64) + ByteArray(64); var sentPings = 0
        val endless = object : java.io.InputStream() {
            var at = 0; val head = start
            override fun read(): Int { val i = at++; return if (i < head.size) head[i].toInt() and 255 else { s2.stuck = true; val k = (i - head.size) % ping.size; if (k == 0) sentPings++; ping[k].toInt() and 255 } }
        }
        val e = assertFailsWith<SshError> { RfbClient(endless, s2, Seen(), { _, _, _ -> null }).run() }; s2.gate.countDown()
        assertEquals("The desktop stopped listening.", e.message); assertTrue(sentPings < 100_000, "$sentPings"); feed.close(); t.join(5_000)
    }

    /** Sizes that a server only claims cost nothing until the data comes. */
    @Test fun claimedSizesTakeNoMemory() {
        val rt = Runtime.getRuntime(); val seen = Seen()
        talk(seen) { noPassword(); init(4000, 3000); out.write(2); until("open") { seen.bells == 1 }; System.gc(); val used = rt.totalMemory() - rt.freeMemory()
            update(1); rect(0, 0, 4000, 3000, 7, short(0x00, 0xff, 0xff, 0xff)); out.write(ByteArray(10)); Thread.sleep(300); System.gc()
            val more = rt.totalMemory() - rt.freeMemory() - used; assertTrue(more < 8_000_000, "$more bytes") }
    }

    @Test fun signIns() {
        // VNC password, with the answer a real server gives for this challenge and password
        val seen = Seen { RfbLogin("", "COW") }; val challenge = ByteArray(16) { it.toByte() }
        assertTrue(talk(seen) {
            hello(); out.write(short(3, 16, 2, 19)); assertEquals(2, inp.read()); out.write(challenge); val got = ByteArray(16).also { inp.readFully(it) }
            val key = short(0xc2, 0xf2, 0xea, 0, 0, 0, 0, 0)   // "COW" with the bits of each letter turned round
            val back = javax.crypto.Cipher.getInstance("DES/ECB/NoPadding").apply { init(2, javax.crypto.spec.SecretKeySpec(key, "DES")) }.doFinal(got); assertContentEquals(challenge, back)
            out.writeInt(1); out.writeInt(3); out.writeBytes("bad")
        } is RfbPasswordRefused); assertEquals(false, seen.wantedUser)
        // A Mac: the server's half of the key exchange, done here
        val mac = Seen { RfbLogin("demo", "pässword") }; val p = java.math.BigInteger.probablePrime(512, Random(1)); val x = java.math.BigInteger("123456789"); val g = java.math.BigInteger.valueOf(5)
        fun fixed(b: java.math.BigInteger) = b.toByteArray().let { a -> ByteArray(64) { i -> a.getOrElse(a.size - 64 + i) { 0 } } }
        talk(mac) {
            hello("003.889"); out.write(short(3, 30, 33, 2)); assertEquals(30, inp.read()); out.writeShort(5); out.writeShort(64); out.write(fixed(p)); out.write(fixed(g.modPow(x, p)))
            val sealed = ByteArray(128).also { inp.readFully(it) }; val theirs = java.math.BigInteger(1, ByteArray(64).also { inp.readFully(it) })
            val key = java.security.MessageDigest.getInstance("MD5").digest(fixed(theirs.modPow(x, p)))
            val plain = javax.crypto.Cipher.getInstance("AES/ECB/NoPadding").apply { init(2, javax.crypto.spec.SecretKeySpec(key, "AES")) }.doFinal(sealed)
            fun str(at: Int) = String(plain.copyOfRange(at, at + 64).takeWhile { it != 0.toByte() }.toByteArray())
            assertEquals("demo" to "pässword", str(0) to str(64))
            out.writeInt(0); init()
        }; assertEquals(true, mac.wantedUser); assertEquals("test", mac.name)
        // Old servers
        for ((v, type) in listOf("003.003" to { f: FakeVnc -> f.out.writeInt(1) }, "003.007" to { f: FakeVnc -> f.out.write(short(1, 1)); f.inp.read(); Unit })) { val s = Seen(); talk(s) { hello(v); type(this); init() }; assertEquals("test", s.name) }
        assertTrue("sign-ins" in talk { hello(); out.write(short(1, 19)) }.message!!)
        assertTrue(talk { hello(); out.write(0); out.writeInt(4); out.writeBytes("full") }.message!!.endsWith("full"))
        assertTrue("VNC server" in talk { out.writeBytes("SSH-2.0-OpenSSH\r\n") }.message!!)
        assertTrue(talk(Seen { throw SignInCancelled() }) { hello(); out.write(short(1, 2)); inp.read(); out.write(challenge); inp.read() } is SignInCancelled)
    }

    @Test fun badPicturesAreRefused() {
        val unreadable = "The desktop sent a picture that NET SSH can't read."
        fun one(f: FakeVnc.() -> Unit) = talk { noPassword(); init(); update(1); f(); s.shutdownOutput(); runCatching { while (inp.read() >= 0) {} } }.message
        assertEquals(unreadable, one { rect(90, 0, 11, 1, 0) }); assertEquals(unreadable, one { rect(0, 0, 5, 5, 1, bytes { writeShort(98); writeShort(0) }) }); assertEquals(unreadable, one { rect(0, 0, 5, 5, 99) })
        assertEquals(unreadable, one { rect(0, 0, 5, 5, 7, short(0x90, 1, 0)) }); assertEquals(unreadable, one { rect(0, 0, 5, 5, 7, short(0xa0)) }); assertEquals(unreadable, one { rect(0, 0, 5, 5, 7, short(0, 3, 9, 9, 9)) })
        assertEquals(unreadable, one { rect(0, 0, 5, 5, 16, short(0x7f, 255, 255, 255)) }); assertEquals(unreadable, one { rect(0, 0, 5, 5, 16, short(255, 255, 255, 255)) })
        assertEquals(unreadable, one { val z = Zip().pack(short(128, 1, 2, 3, 200)); rect(0, 0, 5, 5, 16, bytes { writeInt(z.size); write(z) }) })
        assertEquals(unreadable, one { rect(0, 0, 9999, 9999, -239) }); assertTrue("too large" in (one { rect(0, 0, 65535, 65535, -223) } ?: ""))
        assertTrue("understand" in talk { noPassword(); init(); out.write(77) }.message!!)
    }

    /** What the server sent in the test above, in a file. ConnectionTests in the iOS repo plays the same file and must get the same screen. */
    @Test fun theSameScreenAsOnIPhone() {
        val b = javaClass.getResourceAsStream("/pictures.rfb")!!.readBytes(); val seen = Seen()
        assertFailsWith<SshError> { RfbClient(ByteArrayInputStream(b), ByteArrayOutputStream(), seen, { _, w, h -> IntArray(w * h) { BLUE } }).run() }
        assertEquals("7fa0160270729c18", seen.screen!!.pixels.fold(-0x340d631b7bdddcdbL) { h, p -> (h xor (p.toLong() and 0xffffffffL)) * 0x100000001b3L }.toULong().toString(16))
    }

    /** Whatever a server sends, the connection ends with a message. It never hangs, runs out of memory or crashes. */
    @Test fun nonsenseEndsCleanly() {
        val z = Zip().pack(ByteArray(400) { (it * 7).toByte() }); val rnd = Random(7)
        val good = bytes {
            writeBytes("RFB 003.008\n"); write(short(1, 1)); writeInt(0); writeShort(64); writeShort(48); write(ByteArray(16)); writeInt(1); writeBytes("x")
            fun r(x: Int, w: Int, h: Int, e: Int, b: ByteArray) { writeShort(x); writeShort(0); writeShort(w); writeShort(h); writeInt(e); write(b) }
            write(short(0, 0, 0, 5)); r(0, 4, 4, 0, ByteArray(64)); r(4, 4, 4, 1, ByteArray(4)); r(8, 10, 10, 7, short(0, z.size and 127 or 128, z.size shr 7) + z); r(20, 9, 9, 16, bytes { writeInt(z.size); write(z) }); r(1, 4, 4, -239, ByteArray(68))
            write(short(3, 0, 0, 0, 0, 0, 0, 2, 65, 66)); write(short(2)); write(short(3, 0, 0, 0, 255, 255, 255, 248, 16, 0, 0, 1, 1, 2, 3, 4))
        }
        for (i in 0 until 20_000) {
            val b = good.copyOf(if (i % 3 == 0) 30 + rnd.nextInt(good.size - 30) else good.size); repeat(1 + rnd.nextInt(4)) { b[16 + rnd.nextInt(b.size - 16)] = rnd.nextInt().toByte() }
            val c = RfbClient(ByteArrayInputStream(b), ByteArrayOutputStream(), Seen(), { _, _, _ -> null })
            val e = assertFailsWith<Throwable>("round $i") { c.run() }; assertTrue(e is SshError, "round $i: $e")
        }
    }

    @Test fun zoomingAndPointing() {
        val v = DesktopView(); v.setView(400f, 600f); v.setDesktop(1600, 1200)
        assertEquals(listOf(0.25f, 0f, 150f), listOf(v.scale, v.left, v.top)); assertEquals(800f to 600f, v.px to v.py); assertEquals(800f to 600f, v.at(200f, 300f)); assertEquals(0f to 0f, v.at(-50f, 0f)); assertEquals(1599f to 1199f, v.at(999f, 999f))
        v.zoomBy(4f, 100f, 300f); assertEquals(1f, v.scale); assertEquals(400f to 600f, v.at(100f, 300f), "the same spot stays under the fingers")
        v.zoomBy(100f, 100f, 300f); assertEquals(4f, v.scale); v.zoomBy(0.001f, 0f, 0f); assertEquals(1f, v.zoom); assertEquals(150f, v.top)
        v.zoomBy(4f, 0f, 0f); v.pan(9999f, 9999f); assertEquals(0f to 0f, v.left to v.top); v.pan(-9999f, -9999f); assertEquals(-1200f to -600f, v.left to v.top)
        v.setPointer(0f, 0f, true); assertEquals(0f to 0f, v.left to v.top); v.movePointer(390f, 0f); assertEquals(390f, v.px); assertEquals(352f, v.left + v.px, 0.01f, "the desktop moves along"); v.movePointer(9999f, 9999f); assertEquals(1599f to 1199f, v.px to v.py)
        val place = v.left to v.top; v.setPointer(0f, 0f, false); assertEquals(place, v.left to v.top, "the server's own pointer doesn't move the picture")
        v.setView(300f, 200f); assertTrue(v.left + v.px * v.scale in 0f..300f && v.top + v.py * v.scale in 0f..200f, "still in sight with the keyboard open")
        v.setView(400f, 600f); v.zoomBy(0.001f, 0f, 0f); v.zoomBy(4f, 0f, 0f); val at = v.left to v.top; v.pointAt(399f, 599f); assertEquals(at, v.left to v.top, "a mouse at the edge moves nothing"); assertEquals(v.at(399f, 599f), v.px to v.py)
        DesktopView().run { zoomBy(2f, 1f, 1f); movePointer(1f, 1f); assertEquals(0f, px) }
    }
}
