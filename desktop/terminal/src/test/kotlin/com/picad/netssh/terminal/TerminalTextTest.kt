package com.picad.netssh.terminal

import com.jediterm.core.util.TermSize
import com.picad.netssh.Themes
import kotlin.math.pow
import kotlin.test.*

/** The parts that need no window. */
class TerminalTextTest {
    private fun read(vararg chunks: ByteArray): String {
        val link = FakeLink(); val c = LinkConnector(link) {}
        c.resize(TermSize(80, 24)); chunks.forEach(link::feed); link.end()
        val sb = StringBuilder(); val buf = CharArray(1024)
        while (true) { val n = c.read(buf, 0, buf.size); if (n <= 0) return sb.toString(); sb.append(buf, 0, n) }
    }

    @Test fun charactersSplitAcrossReadsSurvive() {
        val s = "é ދިވެހި 漢字 😀 end"
        assertEquals(s, read(*s.toByteArray().map { byteArrayOf(it) }.toTypedArray()))
        for (cut in 1 until s.toByteArray().size) assertEquals(s, read(s.toByteArray().copyOfRange(0, cut), s.toByteArray().copyOfRange(cut, s.toByteArray().size)))
    }

    @Test fun malformedBytesAreShownAndReadingGoesOn() {
        assertEquals("a\uFFFDb", read(byteArrayOf('a'.code.toByte(), 0xFF.toByte()), "b".toByteArray()))
        assertTrue(read(byteArrayOf(0xE2.toByte(), 0x82.toByte()), "ok".toByteArray()).endsWith("ok"))
        assertEquals("x\uFFFD", read(byteArrayOf('x'.code.toByte(), 0xE2.toByte())))   // ends inside a character
    }

    @Test fun nothingReachesTheLinkBeforeTheFirstSizeOrAfterTheEnd() {
        val link = FakeLink(); val c = LinkConnector(link) {}
        c.write("early"); assertEquals("", link.sent)
        c.resize(TermSize(100, 30)); c.resize(TermSize(90, 20)); c.write("é")
        assertEquals(100 to 30, link.started); assertEquals(listOf(90 to 20), link.sizes.toList()); assertEquals("é", link.sent)
        c.close(); c.close(); c.write("late"); c.resize(TermSize(50, 20))
        assertEquals(1, link.closes); assertEquals("é", link.sent); assertEquals(1, link.sizes.size); assertFalse(c.isConnected)
    }

    @Test fun titles() {
        assertEquals("user@host: ~", cleanTitle(" user@host:\t\u0007 ~\n"))
        assertEquals("file.gpj", cleanTitle("file.\u202Egpj\u200B"))
        assertEquals("", cleanTitle("\u0000\u001b"))
        assertEquals("ދިވެހި 😀", cleanTitle("ދިވެހި 😀"))
        val long = cleanTitle("😀".repeat(5000)); assertEquals(100, long.codePointCount(0, long.length)); assertTrue(long.endsWith("😀…"))
    }

    @Test fun pasteLosesControlCharacters() {
        assertEquals("a\nb\nc\td[201~rm", cleanPaste("a\r\nb\rc\td\u001b[201~rm\u0007\u0003\u007f"))
        assertEquals("201~x", cleanPaste("\u009b201~x"))
        assertFalse('\u001b' in cleanPaste("\u001b\u001b[20\u001b[201~1~"))
    }

    @Test fun snippetsEndWithEnter() {
        assertEquals("df -h\r", typed("df -h")); assertEquals("a\rb\r", typed("a\r\nb\n")); assertEquals("", typed(""))
    }

    @Test fun onlyWebAddresses() {
        assertEquals("https://picad.dev/a?b=1", webUrl("https://picad.dev/a?b=1"))
        for (bad in listOf("file:///etc/passwd", "javascript:alert(1)", "ssh://h", "http://", "https:x", "http://a b", "http://a\u0007", "ms-settings:x", "http://" + "a".repeat(3000))) assertNull(webUrl(bad), bad)
        fun at(line: String, word: String) = urlAt(line, line.indexOf(word))?.url
        assertEquals("http://a.com/x", at("see (http://a.com/x).", "a.com"))
        assertEquals("https://en.org/A_(b)", at("https://en.org/A_(b), ok", "A_"))
        assertNull(at("see http://a.com now", "now")); assertNull(at("file:///etc/passwd", "etc"))
    }

    // ---- Colours

    private fun light(c: Int): Double {
        fun f(v: Int) = (v / 255.0).let { if (it <= 0.03928) it / 12.92 else ((it + 0.055) / 1.055).pow(2.4) }
        return 0.2126 * f(c shr 16 and 255) + 0.7152 * f(c shr 8 and 255) + 0.0722 * f(c and 255)
    }
    private fun contrast(a: Int, b: Int): Double { val x = light(a); val y = light(b); return (maxOf(x, y) + 0.05) / (minOf(x, y) + 0.05) }

    @Test fun ansiTextIsReadableOnEveryTheme() {
        for (t in Themes) {
            val p = if (t.light) LightPalette else DarkPalette
            // Black on a dark theme is the one exception, as in every terminal: programs use it on coloured backgrounds.
            for (i in 0..15) if (t.light || i != 0) contrast(p.getForegroundByColorIndex(i).rgb, t.bg).let { assertTrue(it >= 4.0, "${t.name} $i: $it") }
        }
        for (f in 0..15) for (b in 0..15) contrast(LightPalette.getForegroundByColorIndex(f).rgb, LightPalette.getBackgroundByColorIndex(b).rgb).let { assertTrue(it >= 3.0, "light $f on $b: $it") }
        for (b in 1..6) for (f in listOf(0, 15)) contrast(DarkPalette.getForegroundByColorIndex(f).rgb, DarkPalette.getBackgroundByColorIndex(b).rgb).let { assertTrue(it >= 3.0, "dark $f on $b: $it") }
    }
}
