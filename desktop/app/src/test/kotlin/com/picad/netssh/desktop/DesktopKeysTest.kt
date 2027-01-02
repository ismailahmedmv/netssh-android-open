package com.picad.netssh.desktop

import com.picad.netssh.RfbKeys
import java.awt.event.InputEvent.*
import java.awt.event.KeyEvent
import java.awt.event.KeyEvent.*
import java.awt.event.MouseEvent
import javax.swing.JPanel
import kotlin.test.*

/** The events are the ones that Java gives on Windows, made by hand. */
class DesktopKeysTest {
    private val sent = mutableListOf<String>(); private var now = 1_000L
    private val keys = DesktopKeys(windows = true) { sym, down -> sent += (if (down) "+" else "-") + (if (sym in 0x21..0xff) sym.toChar().toString() else Integer.toHexString(sym)) }
    private val from = JPanel()
    private fun down(code: Int, c: Char = CHAR_UNDEFINED, mods: Int = 0, at: Int = KEY_LOCATION_STANDARD) = keys.event(KeyEvent(from, KEY_PRESSED, now, mods, code, c, at))
    private fun up(code: Int, mods: Int = 0, at: Int = KEY_LOCATION_STANDARD) = keys.event(KeyEvent(from, KEY_RELEASED, now, mods, code, CHAR_UNDEFINED, at))
    private fun typed(c: Char, mods: Int = 0) = keys.event(KeyEvent(from, KEY_TYPED, now, mods, VK_UNDEFINED, c, KEY_LOCATION_UNKNOWN))
    private fun sent(vararg s: String) { assertEquals(s.toList(), sent); sent.clear(); now += 1_000 }
    private val L = KEY_LOCATION_LEFT; private val R = KEY_LOCATION_RIGHT

    @Test fun lettersAndShortcuts() {
        down(VK_A, 'a'); typed('a'); up(VK_A); sent("+a", "-a")
        down(VK_SHIFT, at = L); down(VK_A, 'A', SHIFT_DOWN_MASK); typed('A'); up(VK_SHIFT, at = L); up(VK_A); sent("+ffe1", "+A", "-ffe1", "-A")
        down(VK_CONTROL, at = L); down(VK_W, '\u0017', CTRL_DOWN_MASK); typed('\u0017', CTRL_DOWN_MASK); up(VK_W); up(VK_CONTROL, at = L); sent("+ffe3", "+w", "-w", "-ffe3")
        down(VK_CONTROL, at = L); down(VK_SHIFT, at = L); down(VK_T, '\u0014', CTRL_DOWN_MASK or SHIFT_DOWN_MASK); up(VK_T); up(VK_SHIFT, at = L); down(VK_TAB, '\t', CTRL_DOWN_MASK); up(VK_TAB); down(VK_OPEN_BRACKET, '\u001b', CTRL_DOWN_MASK); up(VK_OPEN_BRACKET); up(VK_CONTROL, at = L)
        sent("+ffe3", "+ffe1", "+T", "-T", "-ffe1", "+ff09", "-ff09", "+[", "-[", "-ffe3")
        down(VK_ALT, at = L); down(VK_F4, mods = ALT_DOWN_MASK); up(VK_F4); up(VK_ALT, at = L); sent("+ffe9", "+ffc1", "-ffc1", "-ffe9")
        down(VK_ENTER, '\n'); typed('\n'); up(VK_ENTER); down(VK_NUMPAD7, '7', at = KEY_LOCATION_NUMPAD); typed('7'); up(VK_NUMPAD7, at = KEY_LOCATION_NUMPAD); sent("+ff0d", "-ff0d", "+7", "-7")
        down(VK_A, 'a'); down(VK_A, 'a'); up(VK_A); sent("+a", "+a", "-a")   // held
        
        for (k in listOf(VK_CAPS_LOCK, VK_NUM_LOCK, VK_WINDOWS, VK_PRINTSCREEN)) { down(k); up(k) }; sent()
    }

    /** Windows only says when the last of both goes up. Elsewhere each has its own end. */
    @Test fun bothShiftKeys() {
        down(VK_SHIFT, at = L); down(VK_SHIFT, at = R); up(VK_SHIFT, at = R); down(VK_A, 'a'); up(VK_A); sent("+ffe1", "+ffe1", "-ffe1", "+a", "-a")
        val x = DesktopKeys(windows = false) { s, d -> sent += (if (d) "+" else "-") + Integer.toHexString(s) }
        for ((id, at) in listOf(KEY_PRESSED to L, KEY_PRESSED to R, KEY_RELEASED to L, KEY_RELEASED to R)) { x.event(KeyEvent(from, id, now, 0, VK_SHIFT, CHAR_UNDEFINED, at)); if (id == KEY_RELEASED) sent += "." }; sent("+ffe1", "+ffe1", ".", "-ffe1", ".")
    }

    /** Ctrl+Alt+Del: Windows keeps the end of these presses, and the next event is all there is to see it by. */
    @Test fun keysWhoseEndIsMissing() {
        val both = CTRL_DOWN_MASK or ALT_DOWN_MASK; fun mouse(time: Long, mods: Int = 0) = keys.check(MouseEvent(from, MouseEvent.MOUSE_MOVED, time, mods, 1, 1, 0, false))
        fun hold() { down(VK_CONTROL, mods = CTRL_DOWN_MASK, at = L); now += 200; down(VK_ALT, mods = both, at = L); sent("+ffe3", "+ffe9") }
        hold(); down(VK_A, 'a'); up(VK_A); sent("-ffe3", "-ffe9", "+a", "-a")
        hold(); mouse(now, both); sent(); mouse(now); sent("-ffe3", "-ffe9")
        hold(); down(VK_A, mods = CTRL_DOWN_MASK); up(VK_A); up(VK_CONTROL, at = L); sent("-ffe9", "+a", "-a", "-ffe3")
        down(VK_SHIFT, mods = SHIFT_DOWN_MASK, at = L); mouse(now - 500); sent("+ffe1"); mouse(now); sent("-ffe1")   // an older mouse event says nothing about it
        down(VK_ALT_GRAPH, at = R); mouse(now + 1, ALT_GRAPH_DOWN_MASK); up(VK_ALT_GRAPH, at = R); sent("+ffe9", "-ffe9")
        down(VK_CONTROL, at = L); down(VK_ALT_GRAPH, at = R); sent("+ffe3", "-ffe3"); down(VK_A, 'a'); up(VK_A); down(VK_CONTROL, at = L); up(VK_CONTROL, at = L); sent("+a", "-a", "+ffe3", "-ffe3")   // AltGr too
    }

    /** Hold 7, press Shift: the key that goes up is called Home then, and Compose doesn't even pass it on. */
    @Test fun numpadWhenShiftOrNumLockChanges() {
        val N = KEY_LOCATION_NUMPAD
        down(VK_NUMPAD7, '7', at = N); down(VK_SHIFT, mods = SHIFT_DOWN_MASK, at = L); up(VK_HOME, at = N); up(VK_SHIFT, at = L); sent("+7", "-7", "+ffe1", "-ffe1")
        down(VK_NUMPAD7, '7', at = N); down(VK_NUM_LOCK); up(VK_NUM_LOCK); sent("+7", "-7"); down(VK_HOME, at = N); up(VK_HOME, at = N); sent("+ff50", "-ff50")
        down(VK_SHIFT, mods = SHIFT_DOWN_MASK, at = L); down(VK_HOME, mods = SHIFT_DOWN_MASK, at = N); up(VK_SHIFT, at = L); sent("+ffe1", "+ff50", "-ff50", "-ffe1")
    }

    @Test fun altGr() {
        // Ctrl comes with it and is let go at once, also each time it repeats, and the events say Ctrl and Alt are down.
        val mods = CTRL_DOWN_MASK or ALT_DOWN_MASK or ALT_GRAPH_DOWN_MASK
        down(VK_CONTROL, at = L); down(VK_ALT_GRAPH, at = R); down(VK_CONTROL, at = L); down(VK_ALT_GRAPH, at = R)
        down(VK_Q, '@', mods); typed('@', mods); up(VK_Q, mods); up(VK_CONTROL, at = L); up(VK_ALT_GRAPH, at = R); sent("+ffe3", "-ffe3", "+@", "-@")
        down(VK_E, '€', 0); up(VK_E); sent("+10020ac", "-10020ac")
        // The US layout has none: the right Alt key is an Alt key.
        down(VK_ALT_GRAPH, at = R); down(VK_F, 'f', ALT_DOWN_MASK or ALT_GRAPH_DOWN_MASK); up(VK_F); up(VK_ALT_GRAPH, at = R); sent("+ffe9", "+f", "-f", "-ffe9")
        // Ctrl+Alt with the left keys stays a shortcut, whatever letter Windows makes of it.
        down(VK_CONTROL, at = L); now += 200; down(VK_ALT, at = L); down(VK_Q, '@', CTRL_DOWN_MASK or ALT_DOWN_MASK); up(VK_Q); up(VK_ALT, at = L); up(VK_CONTROL, at = L); sent("+ffe3", "+ffe9", "+q", "-q", "-ffe9", "-ffe3")
    }

    @Test fun accentsAndOtherCharacters() {
        down(VK_DEAD_CIRCUMFLEX); up(VK_DEAD_CIRCUMFLEX); sent(); down(VK_E, 'e'); typed('ê'); up(VK_E); sent("+ê", "-ê"); down(VK_E, 'e'); typed('e'); up(VK_E); sent("+e", "-e")
        down(VK_DEAD_ACUTE); up(VK_DEAD_ACUTE); down(VK_SHIFT, at = L); down(VK_E, 'E', SHIFT_DOWN_MASK); typed('É'); up(VK_E); up(VK_SHIFT, at = L); sent("+ffe1", "+É", "-É", "-ffe1")
        down(VK_DEAD_ACUTE); up(VK_DEAD_ACUTE); down(VK_X, 'x'); typed('´'); typed('x'); up(VK_X); sent("+´", "-´", "+x", "-x")
        down(VK_DEAD_ACUTE); up(VK_DEAD_ACUTE); down(VK_BACK_SPACE, '\b'); up(VK_BACK_SPACE); down(VK_A, 'a'); up(VK_A); sent("+ff08", "-ff08", "+a", "-a")
        // Alt+0233, and an emoji from Windows' list.
        down(VK_ALT, at = L); for (k in listOf(VK_NUMPAD0, VK_NUMPAD2)) { down(k, '0', ALT_DOWN_MASK, KEY_LOCATION_NUMPAD); up(k, at = KEY_LOCATION_NUMPAD) }; up(VK_ALT, at = L); typed('é'); sent("+ffe9", "-ffe9", "+é", "-é")
        typed('\uD83D'); typed('\uDE00'); sent("+101f600", "-101f600")
    }

    /** What started in a menu or a button must not end on the desktop. */
    @Test fun forgets() {
        down(VK_A, 'a'); sent("+a"); keys.clear(); up(VK_A); sent(); keys.clear(); typed(' '); up(VK_SPACE); sent()
    }
    @Test fun everyNumberIsAKeysym() = assertEquals(0xffc9, RfbKeys.f(12))
}
