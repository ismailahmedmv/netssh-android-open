package com.picad.netssh

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.Composable

/** Two looks (iOS 27 = solid, Liquid Glass = translucent over a colour wallpaper), each light + dark. */
data class Palette(
    val dark: Boolean, val glass: Boolean, val bg: Color, val solid: Color, val panel: Color, val card: Color, val chip: Color,
    val accent: Color, val onAccent: Color, val ink: Color, val muted: Color, val bar: Color, val stroke: Color, val radius: Dp,
    val wall: List<Pair<Offset, Color>> = emptyList(), val wallBase: Color = bg,
)

/** Saved values, which stay the same for existing users. [styleLabel] gives the names shown in Settings. */
val STYLES = listOf("iOS 27", "Liquid Glass"); val APPEARANCES = listOf("System", "Light", "Dark")

fun styleLabel(s: String) = if (s == "Liquid Glass") "Glass" else "Solid"

fun paletteFor(style: String, appearance: String, systemDark: Boolean): Palette {
    val dark = when (appearance) { "Light" -> false; "Dark" -> true; else -> systemDark }
    return if (style == "Liquid Glass") {
        if (dark) Palette(true, true, Color.Transparent, Color(0xFF0B1222), Color(0xFF18203A), Color(0x1AFFFFFF), Color(0x29FFFFFF),
            Color(0xFF64D2FF), Color(0xFF04121F), Color.White, Color(0x9EEBEBF5), Color(0x33FFFFFF), Color(0x38FFFFFF), 22.dp,
            listOf(Offset(.15f, .12f) to Color(0xFF1D6FA5), Offset(.9f, .32f) to Color(0xFF6A3FB5), Offset(.3f, .85f) to Color(0xFF0F8F86)), Color(0xFF070B18))
        else Palette(false, true, Color.Transparent, Color(0xFFEFF3FB), Color(0xFFF6F8FD), Color(0x8CFFFFFF), Color(0xB3FFFFFF),
            Color(0xFF007AFF), Color.White, Color(0xFF0B1020), Color(0xB33C3C43), Color(0x99FFFFFF), Color(0xE6FFFFFF), 22.dp,
            listOf(Offset(.12f, .1f) to Color(0xFF9AD9FF), Offset(.92f, .3f) to Color(0xFFD7B8FF), Offset(.25f, .88f) to Color(0xFF9FF2DC)), Color(0xFFEEF2FB))
    } else {
        if (dark) Palette(true, false, Color.Black, Color.Black, Color(0xFF1C1C1E), Color(0xFF1C1C1E), Color(0xFF2C2C2E),
            Color(0xFF0A84FF), Color.White, Color.White, Color(0xFF8E8E93), Color(0xFF161618), Color.Transparent, 14.dp)
        else Palette(false, false, Color(0xFFF2F2F7), Color(0xFFF2F2F7), Color.White, Color.White, Color(0xFFE5E5EA),
            Color(0xFF007AFF), Color.White, Color.Black, Color(0xFF6C6C70), Color(0xFFF9F9F9), Color.Transparent, 14.dp)
    }
}

object Look {
    val p = mutableStateOf(paletteFor("iOS 27", "Dark", true))
    /** Whether the terminal on the screen is light. Null: no terminal. */
    val terminalLight = mutableStateOf<Boolean?>(null)
}

val Navy: Color get() = Look.p.value.bg
val Panel: Color get() = Look.p.value.panel
val Chip: Color get() = Look.p.value.chip
val Accent: Color get() = Look.p.value.accent
val OnAccent: Color get() = Look.p.value.onAccent
val PillBg: Color get() = Look.p.value.accent.copy(alpha = .18f)
val CardBg: Color get() = Look.p.value.card
val Muted: Color get() = Look.p.value.muted
val Ink: Color get() = Look.p.value.ink
val Stroke: Color get() = Look.p.value.stroke
val Radius: Dp get() = Look.p.value.radius
/** Errors and Delete buttons. The light red is hard to read on white. */
val Danger: Color get() = if (Look.p.value.dark) Color(0xFFFF6B6B) else Color(0xFFC62828)
/** For places with room for one short line, such as the tab bar: grows with the phone's text size, up to [scale]. */
@Composable fun TextUnit.atMost(scale: Float): TextUnit = this * (scale / LocalDensity.current.fontScale).coerceAtMost(1f)
val Cyan = Color(0xFF7FE3FF)

/** Draws the Liquid Glass wallpaper (soft colour blobs) or the plain background. */
fun Modifier.wallpaper(p: Palette): Modifier = drawBehind {
    drawRect(p.wallBase)
    p.wall.forEach { (o, c) ->
        val center = Offset(o.x * size.width, o.y * size.height); val r = size.maxDimension * .5f
        drawCircle(Brush.radialGradient(listOf(c, c.copy(alpha = 0f)), center, r), r, center)
    }
}

/** Card surface: translucent with a hairline highlight in glass, solid otherwise. */
fun Modifier.card(radius: Dp = Radius, color: Color = CardBg): Modifier {
    val s = RoundedCornerShape(radius)
    return this.then(Modifier.background(color, s)).then(if (Look.p.value.glass) Modifier.border(1.dp, Stroke, s) else Modifier)
}
