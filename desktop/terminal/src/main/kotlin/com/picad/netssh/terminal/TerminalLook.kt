package com.picad.netssh.terminal

import com.jediterm.core.Color
import com.jediterm.terminal.TerminalColor
import com.jediterm.terminal.TextStyle
import com.jediterm.terminal.emulator.ColorPalette
import com.jediterm.terminal.model.StyleState
import com.jediterm.terminal.model.TerminalTypeAheadSettings
import com.jediterm.terminal.ui.TerminalActionPresentation
import com.jediterm.terminal.ui.settings.DefaultSettingsProvider
import com.picad.netssh.Theme
import java.awt.Font
import java.awt.GraphicsEnvironment
import java.awt.event.InputEvent.CTRL_DOWN_MASK
import java.awt.event.InputEvent.SHIFT_DOWN_MASK
import java.awt.event.KeyEvent.*
import javax.swing.KeyStroke
import java.awt.Color as AwtColor

/** The 16 ANSI colours. Text and backgrounds have their own sets: a red that is good for text on the theme is too bright, or too dark, behind text. */
internal class Palette(private val text: IntArray, private val back: IntArray) : ColorPalette() {
    public override fun getForegroundByColorIndex(colorIndex: Int) = Color(text[colorIndex])
    public override fun getBackgroundByColorIndex(colorIndex: Int) = Color(back[colorIndex])
}

//                               black     red       green     yellow    blue      magenta   cyan      white
internal val DarkPalette = Palette(
    intArrayOf(0x1B1E27, 0xFF7178, 0x3DD68C, 0xE9C46A, 0x6EA8FF, 0xD38BF5, 0x4FD1D9, 0xD0D5E0,
               0x8790A3, 0xFF9297, 0x6BEFAE, 0xFFDD8A, 0x93C0FF, 0xE3AEFF, 0x82E6EC, 0xFFFFFF),
    intArrayOf(0x14161D, 0xB93E47, 0x2A8052, 0x8F6A14, 0x2F6BD0, 0x9148B5, 0x1C7C8A, 0xB8BFCC,
               0x4A5264, 0xC94D56, 0x2F8D5B, 0x9C751A, 0x3D79DE, 0x9F57C3, 0x238A99, 0xF0F2F6))
// On light, text is always dark and backgrounds always pale, so white-on-blue stays readable too.
internal val LightPalette = Palette(
    intArrayOf(0x202020, 0xB3261E, 0x1B6E3A, 0x7A5200, 0x1A56C4, 0x8A2BA8, 0x0B6A78, 0x545965,
               0x646A79, 0xC02820, 0x1A7439, 0x805600, 0x205ED0, 0x9632B6, 0x0A6F7E, 0x33363D),
    intArrayOf(0xD5D8DE, 0xF8C9C6, 0xBFE6CB, 0xF3DFA6, 0xC3D9FF, 0xE8CCF5, 0xBCE4EA, 0xE4E6EA,
               0xCDD1D9, 0xF9C2BE, 0xB2E2C1, 0xEFD78C, 0xB9D2FF, 0xE4C3F4, 0xAEDEE6, 0xFFFFFF))

internal fun mix(a: Int, b: Int, share: Double): AwtColor {
    fun ch(shift: Int) = ((a shr shift and 255) * (1 - share) + (b shr shift and 255) * share).toInt()
    return AwtColor(ch(16), ch(8), ch(0))
}
/** Colours for the parts around the text: menu, find bar, scroll bar. */
internal val Theme.panel get() = mix(bg, fg, 0.08)
internal val Theme.line get() = mix(bg, fg, 0.25)
internal val Theme.ink get() = if (light) AwtColor(0x202020) else AwtColor(0xE6E9F0)

private val wanted = listOf("Cascadia Mono", "Consolas", "JetBrains Mono", "Menlo", "DejaVu Sans Mono")
private val family by lazy {
    val have = GraphicsEnvironment.getLocalGraphicsEnvironment().availableFontFamilyNames.toSet()
    wanted.firstOrNull { it in have } ?: Font.MONOSPACED
}

private fun keys(name: String, vararg k: KeyStroke) = TerminalActionPresentation(name, k.toList())
private fun key(code: Int, mods: Int) = KeyStroke.getKeyStroke(code, mods)
internal const val CTRL_SHIFT = CTRL_DOWN_MASK or SHIFT_DOWN_MASK

/** Read by JediTerm at every paint, so a change shows at once. */
internal class TerminalLook(@Volatile var theme: Theme, fontSize: Int, @Volatile var backspaceCtrlH: Boolean) : DefaultSettingsProvider() {
    @Volatile var size = fontSize.coerceIn(FONT_SIZES); set(v) { field = v.coerceIn(FONT_SIZES) }

    /** Reset means "no colour of its own", so old text follows a theme change. The default foreground here is only used to draw the cursor block. */
    val styles = object : StyleState() {
        override fun reset() { current = TextStyle.EMPTY }
        override fun getDefaultForeground() = color(theme.cursor)
        override fun getDefaultBackground() = color(theme.bg)
    }
    private fun color(c: Int) = TerminalColor.rgb(c shr 16 and 255, c shr 8 and 255, c and 255)

    override fun getDefaultForeground() = color(theme.fg)
    override fun getDefaultBackground() = color(theme.bg)
    @Deprecated("JediTerm asks for it") override fun getDefaultStyle() = TextStyle(defaultForeground, defaultBackground)
    override fun getTerminalColorPalette() = if (theme.light) LightPalette else DarkPalette
    override fun useInverseSelectionColor() = false
    override fun getSelectionColor() = if (theme.light) TextStyle(color(0x101010), color(0xA9CBFF)) else TextStyle(color(0xFFFFFF), color(0x3F5FA8))
    override fun getFoundPatternColor() = TextStyle(color(0x101010), color(0xFFD54A))

    override fun getTerminalFont() = Font(family, Font.PLAIN, size)
    override fun getTerminalFontSize() = size.toFloat()
    override fun getBufferMaxLinesCount() = 10_000
    override fun audibleBell() = false
    override fun caretBlinkingMs() = 530
    // Guessing the echo before the server answers can show wrong text (passwords, full-screen programs).
    override fun getTypeAheadSettings() = TerminalTypeAheadSettings(false, 0, TextStyle.EMPTY)

    // Ctrl+letter always goes to the server, so every shortcut here has Shift.
    override fun getCopyActionPresentation() = keys("Copy", key(VK_C, CTRL_SHIFT), key(VK_INSERT, CTRL_DOWN_MASK))
    override fun getPasteActionPresentation() = keys("Paste", key(VK_V, CTRL_SHIFT), key(VK_INSERT, SHIFT_DOWN_MASK))
    override fun getFindActionPresentation() = keys("Find", key(VK_F, CTRL_SHIFT))
    override fun getClearBufferActionPresentation() = keys("Clear")
    override fun getLineUpActionPresentation() = keys("Line Up", key(VK_UP, CTRL_SHIFT))
    override fun getLineDownActionPresentation() = keys("Line Down", key(VK_DOWN, CTRL_SHIFT))

    companion object { val FONT_SIZES = 11..20 }
}
