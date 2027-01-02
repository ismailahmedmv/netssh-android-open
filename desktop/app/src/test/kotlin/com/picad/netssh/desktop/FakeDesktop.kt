package com.picad.netssh.desktop

import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.forward.AcceptAllForwardingFilter
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyPairGenerator
import java.util.Collections
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

/** A pretend VNC server on localhost. It shows [picture] and keeps what the user does, each as words: "key 97 down", "mouse 10 20 1", "text hello". */
class FakeDesktop(private val picture: BufferedImage, private val password: String? = null, private val mac: Boolean = false) : AutoCloseable {
    val got = LinkedBlockingQueue<String>()
    /** Pictures that were asked for, and how often someone connected. */
    @Volatile var asked = 0; @Volatile var calls = 0
    private val server = ServerSocket(0, 5, InetAddress.getByName("localhost")); val port = server.localPort
    private val open = Collections.synchronizedList(mutableListOf<Socket>()); @Volatile private var out: DataOutputStream? = null
    init { thread(isDaemon = true) { runCatching { while (true) { val s = server.accept(); open += s; calls++; thread(isDaemon = true) { runCatching { s.use(::serve) } } } } } }

    private fun serve(s: Socket) {
        val i = DataInputStream(s.getInputStream().buffered()); val o = DataOutputStream(s.getOutputStream().buffered(1 shl 16)); fun send(f: DataOutputStream.() -> Unit) = synchronized(o) { o.f(); o.flush() }
        send { writeBytes("RFB 003.008\n") }; i.readFully(ByteArray(12)); val type = if (mac) 30 else if (password != null) 2 else 1
        send { write(byteArrayOf(1, type.toByte())) }; i.read()
        val ok = when (type) {
            2 -> { val c = ByteArray(16) { (it * 7).toByte() }; send { write(c) }; val a = ByteArray(16).also(i::readFully)
                val k = ByteArray(8) { n -> (Integer.reverse(password!!.toByteArray().getOrElse(n) { 0 }.toInt() and 255) ushr 24).toByte() }; a.contentEquals(Cipher.getInstance("DES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(k, "DES")) }.doFinal(c)) }
            30 -> { send { writeShort(2); writeShort(16); write(ByteArray(16) { 0x7f }); write(ByteArray(16) { 3 }) }; i.readFully(ByteArray(144)); true }
            else -> true
        }
        send { writeInt(if (ok) 0 else 1); if (!ok) { writeInt(5); writeBytes("wrong") } }; if (!ok) return
        i.read(); send { writeShort(picture.width); writeShort(picture.height); write(ByteArray(16)); writeInt(4); writeBytes("desk") }
        out = o; var first = true
        while (true) when (val m = i.read()) {
            -1 -> return
            0 -> i.skipNBytes(19)
            2 -> { i.read(); i.skipNBytes(i.readUnsignedShort() * 4L) }
            3 -> { i.skipNBytes(9); asked++; if (first) { first = false; part(0, 0, picture.width, picture.height); send { write(byteArrayOf(0, 0)); writeShort(2); rect(2, 2, 22, 26, -239, arrow()); rect(picture.width / 2, picture.height / 2, 0, 0, -232, ByteArray(0)) } } }
            4 -> { val down = i.read() == 1; i.readShort(); got += "key ${i.readInt()} ${if (down) "down" else "up"}" }
            5 -> { val b = i.read(); got += "mouse ${i.readUnsignedShort()} ${i.readUnsignedShort()} $b" }
            6 -> { i.skipNBytes(3); got += "text " + ByteArray(i.readInt()).also(i::readFully).toString(Charsets.ISO_8859_1) }
            150 -> i.skipNBytes(9)
            else -> error("message $m")
        }
    }
    private fun DataOutputStream.rect(x: Int, y: Int, w: Int, h: Int, enc: Int, b: ByteArray) { for (v in listOf(x, y, w, h)) writeShort(v); writeInt(enc); write(b) }
    private fun raw(p: BufferedImage, x: Int, y: Int, w: Int, h: Int) = ByteArrayOutputStream(w * h * 4).apply { for (v in p.getRGB(x, y, w, h, null, 0, w)) { write(v); write(v shr 8); write(v shr 16); write(v ushr 24) } }.toByteArray()
    private fun arrow(): ByteArray {
        val p = BufferedImage(22, 26, BufferedImage.TYPE_INT_ARGB); val path = java.awt.geom.Path2D.Float().apply { moveTo(2f, 2f); for ((x, y) in listOf(2 to 21, 7 to 16, 11 to 24, 14 to 22, 10 to 14, 17 to 14)) lineTo(x.toFloat(), y.toFloat()); closePath() }
        p.createGraphics().run { color = Color.WHITE; fill(path); color = Color.BLACK; draw(path) }
        return raw(p, 0, 0, 22, 26) + ByteArray(3 * 26) { i -> var b = 0; for (x in 0 until 8) if (i % 3 * 8 + x < 22 && p.getRGB(i % 3 * 8 + x, i / 3) ushr 24 != 0) b = b or (128 shr x); b.toByte() }
    }
    /** Sends this part of the picture as it is now. */
    fun part(x: Int, y: Int, w: Int, h: Int) = out!!.let { o -> synchronized(o) { o.write(byteArrayOf(0, 0)); o.writeShort(1); o.rect(x, y, w, h, 0, raw(picture, x, y, w, h)); o.flush() } }
    /** Draws on the desktop, without sending it. */
    fun picture(f: java.awt.Graphics2D.() -> Unit) = picture.createGraphics().f()
    /** Text was copied on the desktop. */
    fun copied(text: String) = out!!.let { o -> synchronized(o) { o.write(ByteArray(4).also { it[0] = 3 }); o.writeInt(text.length); o.writeBytes(text); o.flush() } }
    fun hangUp() = synchronized(open) { open.toList() }.forEach { it.close() }
    fun next(): String = got.poll(10, TimeUnit.SECONDS) ?: error("nothing came")
    /** What came up to now, once nothing new comes for a moment. */
    fun all(ms: Long = 300): List<String> = generateSequence { got.poll(ms, TimeUnit.MILLISECONDS) }.toList()
    override fun close() { server.close(); hangUp() }

    companion object {
        fun plain(w: Int, h: Int, rgb: Int = 0x204060) = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB).apply { createGraphics().run { color = Color(rgb); fillRect(0, 0, w, h) } }
        /** Something like a real desktop. */
        fun sample() = BufferedImage(1920, 1080, BufferedImage.TYPE_INT_RGB).apply { createGraphics().run {
            setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON); setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            fun box(c: Int, x: Int, y: Int, w: Int, h: Int) { color = Color(c); fillRoundRect(x, y, w, h, 12, 12) }
            fun text(s: String, c: Int, x: Int, y: Int, mono: Boolean = false) { color = Color(c); font = Font(if (mono) "DejaVu Sans Mono" else "Inter", Font.PLAIN, 20); drawString(s, x, y) }
            color = Color(0x2A3642); fillRect(0, 0, 1920, 1080); color = Color(0x1A222B); fillRect(0, 0, 1920, 48); text("Applications · Places", 0xDCE4EC, 24, 31); text("Sat 13 Dec 11:14", 0xDCE4EC, 1740, 31)
            box(0xFFFFFF, 154, 103, 1303, 891); box(0xE8EBEE, 154, 103, 1303, 58); text("Web browser", 0x222222, 288, 139); box(0xF1F3F4, 175, 171, 1261, 42); text("example.com/dashboard", 0x444444, 195, 199)
            box(0xD5DAE1, 192, 262, 552, 31); box(0xE5E9EF, 192, 314, 1104, 17); box(0xE5E9EF, 192, 351, 1030, 17); for (i in 0..2) box(0xEDF0F5, 192 + i * 417, 406, 393, 223); box(0xE5E9EF, 192, 650, 932, 17); box(0xE5E9EF, 192, 687, 835, 17)
            box(0x10161D, 1543, 120, 326, 240); text("$ uptime", 0x8EE28E, 1560, 155, true); text("up 12 days, 3 users", 0x8EE28E, 1560, 185, true)
        } }
    }
}

/** A real SSH server on this computer that lets connections through. User "u", password "pw". */
class ForwardingServer : AutoCloseable {
    private val server = SshServer.setUpDefaultServer().apply {
        host = "127.0.0.1"; port = 0; keyPairProvider = KeyPairProvider.wrap(KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair())
        passwordAuthenticator = PasswordAuthenticator { u, p, _ -> u == "u" && p == "pw" }; forwardingFilter = AcceptAllForwardingFilter.INSTANCE; start()
    }
    val port get() = server.port
    override fun close() = server.stop(true)
}
