package com.picad.netssh.desktop

import com.picad.netssh.AppDirs
import com.picad.netssh.RfbKeys
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.KeyEvent.*

internal const val PRINT_SCREEN = 0xff61

/** Keys that aren't characters. */
private val named = mapOf(VK_ENTER to RfbKeys.RETURN, VK_ESCAPE to RfbKeys.ESCAPE, VK_BACK_SPACE to RfbKeys.BACKSPACE, VK_TAB to RfbKeys.TAB, VK_INSERT to RfbKeys.INSERT, VK_DELETE to RfbKeys.DELETE,
    VK_HOME to RfbKeys.HOME, VK_END to RfbKeys.END, VK_PAGE_UP to RfbKeys.PAGE_UP, VK_PAGE_DOWN to RfbKeys.PAGE_DOWN, VK_LEFT to RfbKeys.LEFT, VK_RIGHT to RfbKeys.RIGHT, VK_UP to RfbKeys.UP, VK_DOWN to RfbKeys.DOWN,
    VK_KP_LEFT to RfbKeys.LEFT, VK_KP_RIGHT to RfbKeys.RIGHT, VK_KP_UP to RfbKeys.UP, VK_KP_DOWN to RfbKeys.DOWN, VK_SHIFT to RfbKeys.SHIFT, VK_CONTROL to RfbKeys.CTRL, VK_ALT to RfbKeys.ALT,
    VK_PAUSE to 0xff13, VK_CONTEXT_MENU to 0xff67) + (1..12).associate { VK_F1 + it - 1 to RfbKeys.f(it) }

/** The keys whose character is their number. */
private val plain = setOf(VK_SPACE, VK_COMMA, VK_MINUS, VK_PERIOD, VK_SLASH, VK_SEMICOLON, VK_EQUALS, VK_OPEN_BRACKET, VK_BACK_SLASH, VK_CLOSE_BRACKET)

/**
 * Turns this PC's key events into the desktop's. What is sent is the character that this PC's keyboard gives, so both don't need the same layout.
 * Caps Lock and Num Lock count here and aren't sent, or they would count twice. Windows keeps its own key and Print Screen for itself.
 */
class DesktopKeys(private val windows: Boolean = AppDirs.isWindows, private val send: (sym: Int, down: Boolean) -> Unit) {
    /** The keys that are down and what each sent, so that the same is let go. */
    private val down = HashMap<Int, Int>()
    /** The AltGr key is down, which types characters and isn't Ctrl+Alt. */
    var altGr = false; private set
    private var ctrlAt = 0L; private var last = 0L
    private enum class Accent { NONE, WAITS, MEETS }
    private var accent = Accent.NONE
    /** The last key press sent nothing, so its character has to. */
    private var typed = false; private var high = 0.toChar()

    /** The desktop has the Shift key down. */
    val shift get() = RfbKeys.SHIFT in down.values

    /** Forgets what is down. */
    fun clear() { down.clear(); altGr = false; accent = Accent.NONE; typed = false; high = 0.toChar() }

    fun event(e: KeyEvent) { last = e.`when`; when (e.id) { KEY_PRESSED -> press(e); KEY_RELEASED -> release(e); KEY_TYPED -> type(e) } }

    /**
     * Lets go of Shift, Ctrl and Alt when [e], a later event, says that they are up. Windows keeps the end of a key press for itself when it shows its own screen, as for Ctrl+Alt+Del.
     * Only newer events count: Compose also repeats an old mouse event when something moves under the mouse.
     */
    fun check(e: InputEvent) {
        if (e.`when` <= last && e !is KeyEvent) return
        if (!e.isShiftDown) letGo(RfbKeys.SHIFT); if (!e.isControlDown) letGo(RfbKeys.CTRL); if (!e.isAltDown && !e.isAltGraphDown) letGo(RfbKeys.ALT)
        if (windows && !e.isAltDown && !e.isAltGraphDown) altGr = false
    }
    private fun letGo(sym: Int) = down.filterValues { it == sym }.keys.forEach(::up)
    /** The same key of the number pad is 7 or Home, by Shift and Num Lock. When one of them changes, the end of the press would be that of another key. */
    private fun letGoOfNumpad() = down.keys.filter { it % 8 == KEY_LOCATION_NUMPAD }.forEach(::up)

    private fun id(e: KeyEvent) = (if (e.keyCode != VK_UNDEFINED) e.keyCode else e.extendedKeyCode) * 8 + e.keyLocation

    private fun press(e: KeyEvent) {
        typed = true; if (accent == Accent.MEETS) accent = Accent.NONE
        val left = e.keyLocation != KEY_LOCATION_RIGHT
        when (e.keyCode) { VK_SHIFT, VK_NUM_LOCK -> letGoOfNumpad(); VK_CONTROL, VK_ALT, VK_ALT_GRAPH -> {}; else -> check(e) }
        when (e.keyCode) {
            VK_CAPS_LOCK, VK_NUM_LOCK, VK_SCROLL_LOCK, VK_WINDOWS, VK_META, VK_PRINTSCREEN -> return
            VK_CONTROL -> if (left) { if (altGr) return; ctrlAt = e.`when` }
            // AltGr types letters such as @. Windows presses Ctrl just before it. The desktop gets that and its end at once, before the letter, so the letter isn't a shortcut. Without that Ctrl it is just another Alt key.
            VK_ALT, VK_ALT_GRAPH -> if (e.keyCode == VK_ALT_GRAPH || !left) {
                if (altGr) return
                val ctrl = down.keys.firstOrNull { it / 8 == VK_CONTROL && it % 8 != KEY_LOCATION_RIGHT }?.takeIf { e.`when` - ctrlAt < 50 }
                if (ctrl != null || !windows && e.keyCode == VK_ALT_GRAPH) { altGr = true; ctrl?.let(::up); return }
                down[id(e)] = RfbKeys.ALT; return send(RfbKeys.ALT, true)
            }
            in VK_NUMPAD0..VK_NUMPAD9 -> if (windows && e.isAltDown && !e.isControlDown) return   // Alt+0233: Windows gives the character at the end
            in VK_DEAD_GRAVE..VK_DEAD_SEMIVOICED_SOUND -> { accent = Accent.WAITS; return }
        }
        val name = named[e.keyCode]
        if (accent == Accent.WAITS) { if (name == null) { accent = Accent.MEETS; return }; if (name !in RfbKeys.SHIFT..RfbKeys.ALT) accent = Accent.NONE }
        val sym = down[id(e)] ?: name ?: letter(e) ?: return
        typed = false; down[id(e)] = sym; send(sym, true)   // a key that is held repeats
    }

    private fun letter(e: KeyEvent): Int? {
        val c = e.keyChar; val shortcut = e.isControlDown && !altGr
        if (c != CHAR_UNDEFINED && c >= ' ' && c.code != 0x7f && !c.isSurrogate() && !(shortcut && e.isAltDown)) return RfbKeys.of(c.code)
        if (!shortcut) return null
        // With Ctrl, the character is a control character. The desktop wants the letter.
        val k = e.keyCode; val x = e.extendedKeyCode - 0x1000000
        val base = when { k in VK_A..VK_Z -> k + 32; k in VK_0..VK_9 || k in plain -> k; k == VK_BACK_QUOTE -> '`'.code; k == VK_QUOTE -> '\''.code; k in VK_NUMPAD0..VK_NUMPAD9 -> k - VK_NUMPAD0 + '0'.code; x > 0 -> Character.toLowerCase(x); else -> return null }
        return RfbKeys.of(if (e.isShiftDown) Character.toUpperCase(base) else base)
    }

    private fun release(e: KeyEvent) {
        typed = true   // Alt+0233 comes after Alt went up
        if (e.keyCode == VK_ALT_GRAPH || e.keyCode == VK_ALT && e.keyLocation == KEY_LOCATION_RIGHT) altGr = false
        // With both Shift keys down, Windows only says when the last one goes up.
        if (e.keyCode == VK_SHIFT) { letGoOfNumpad(); if (windows) letGo(RfbKeys.SHIFT) }
        up(id(e))
    }
    private fun up(id: Int) { val sym = down.remove(id) ?: return; if (sym !in down.values) send(sym, false) }

    /** Characters that no single key press gives: with an accent, or from Windows' emoji list. */
    private fun type(e: KeyEvent) {
        val c = e.keyChar
        if (!typed || c < ' ' || c.code == 0x7f || c == CHAR_UNDEFINED) return
        if (c.isHighSurrogate()) { high = c; return }
        val sym = RfbKeys.of(if (c.isLowSurrogate()) Character.toCodePoint(high, c) else c.code); send(sym, true); send(sym, false)
    }
}
