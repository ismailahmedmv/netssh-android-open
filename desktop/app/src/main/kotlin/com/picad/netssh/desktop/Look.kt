package com.picad.netssh.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.SystemFont
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.awt.GraphicsEnvironment

/** The app's colours (hosts, terminal and sync). */
object Ui {
    val accent = Color(0xFF2563EB); val accentDark = Color(0xFF1D4ED8); val danger = Color(0xFFB42318); val good = Color(0xFF16A34A); val idle = Color(0xFF9AA3AF)
    val ink = Color(0xFF1B1F24); val soft = Color(0xFF3D4652); val body = Color(0xFF4A5563); val muted = Color(0xFF5B6472)
    val strip = Color(0xFFDFE4EC); val page = Color(0xFFF6F8FB); val card = Color.White
    val line = Color(0xFFE0E5EC); val edge = Color(0xFFD3DAE4); val rule = Color(0xFFEEF1F5)
    val chosen = Color(0xFFE3EBFB); val hover = Color(0xFFF3F7FE); val press = Color(0xFFE9EDF3)
    val note = Color(0xFFEEF4FF); val noteEdge = Color(0xFFD6E3FB); val noteInk = Color(0xFF27364D)

    /** Around the terminal: status bar and side panel. */
    object Dark {
        val panel = Color(0xFF1C2027); val item = Color(0xFF20252D); val line = Color(0xFF2A2F38); val chosen = Color(0xFF2A3140); val hover = Color(0xFF262C36)
        val ink = Color(0xFFE6E9EE); val soft = Color(0xFFB8BFCA); val muted = Color(0xFF9AA3AF); val link = Color(0xFF8AB4FF); val danger = Color(0xFFFF9297)
    }
}

private val installed by lazy { runCatching { GraphicsEnvironment.getLocalGraphicsEnvironment().availableFontFamilyNames.toSet() }.getOrDefault(emptySet()) }
@OptIn(androidx.compose.ui.text.ExperimentalTextApi::class)
private fun family(fallback: FontFamily, vararg wanted: String): FontFamily {
    val name = wanted.firstOrNull { it in installed } ?: return fallback
    return FontFamily(listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold).map { SystemFont(name, it) })
}
val UiFont by lazy { family(FontFamily.SansSerif, "Segoe UI Variable Text", "Segoe UI Variable", "Segoe UI", "Inter") }
val MonoFont by lazy { family(FontFamily.Monospace, "Cascadia Mono", "Consolas", "JetBrains Mono", "DejaVu Sans Mono") }

fun style(size: TextUnit = 14.sp, color: Color = Ui.ink, weight: FontWeight = FontWeight.Normal, mono: Boolean = false, lineHeight: TextUnit = TextUnit.Unspecified) =
    TextStyle(color = color, fontSize = size, fontWeight = weight, fontFamily = if (mono) MonoFont else UiFont, lineHeight = lineHeight)

/** Text. With [lines] set, longer text ends in an ellipsis. */
@Composable fun Txt(text: String, modifier: Modifier = Modifier, size: TextUnit = 14.sp, color: Color = Ui.ink, weight: FontWeight = FontWeight.Normal, mono: Boolean = false,
    lines: Int = Int.MAX_VALUE, lineHeight: TextUnit = TextUnit.Unspecified) =
    BasicText(text, modifier, style(size, color, weight, mono, lineHeight), overflow = if (lines == Int.MAX_VALUE) TextOverflow.Clip else TextOverflow.Ellipsis, maxLines = lines)

/** Line icons on a 24 by 24 grid. */
enum class Icon(internal val path: String) {
    TERMINAL("M6 4h12a3 3 0 0 1 3 3v10a3 3 0 0 1 -3 3h-12a3 3 0 0 1 -3 -3v-10a3 3 0 0 1 3 -3z M7 9l3 3l-3 3 M12 15h5"),
    FOLDER("M3 7h6l2 2h10v10h-18z"), FILE("M6 3h8l4 4v14h-12z M14 3v4h4"), LINK("M9 15l6 -6 M8 9l-2 2a3.5 3.5 0 0 0 5 5l2 -2 M16 15l2 -2a3.5 3.5 0 0 0 -5 -5l-2 2"),
    SEARCH("M4 11a7 7 0 1 0 14 0a7 7 0 1 0 -14 0 M20 20l-4 -4"), PLUS("M12 5v14 M5 12h14"), CLOSE("M6 6l12 12 M18 6l-12 12"), CHECK("M5 13l4 4l10 -10"),
    KEY("M4 15a4 4 0 1 0 8 0a4 4 0 1 0 -8 0 M11 12l9 -9 M16 7l3 3"), CODE("M8 7l-5 5l5 5 M16 7l5 5l-5 5"), ARROWS("M4 8h15l-3 -3 M20 16h-15l3 3"),
    SHIELD("M12 3l8 3v6c0 5 -3.5 8 -8 9c-4.5 -1 -8 -4 -8 -9v-6z M8.5 12l2.5 2.5l4.5 -4.5"), CLOUD("M7 18a4 4 0 0 1 0 -8a5.5 5.5 0 0 1 10.6 1.2a3.5 3.5 0 0 1 -0.6 6.8z"),
    UP("M12 19v-14 M6 11l6 -6l6 6"), UPLOAD("M12 15v-11 M7 9l5 -5l5 5 M4 16v4h16v-4"), DOWN("M12 5v14 M6 13l6 6l6 -6"), CHEVRON("M6 9l6 6l6 -6"), REFRESH("M20 12a8 8 0 1 1 -2.5 -5.8 M20 3v4.5h-4.5"), NEW_FOLDER("M3 7h6l2 2h10v10h-18z M12 11.5v5 M9.5 14h5"),
    MINIMIZE("M5 12h14"), MAXIMIZE("M5 5h14v14h-14z"), RESTORE("M5 8h11v11h-11z M8 8v-3h11v11h-3"), MORE("M5 12h.01 M12 12h.01 M19 12h.01"), COPY("M8 8h12v12h-12z M16 8v-4h-12v12h4"), DESKTOP("M3 5h18v11h-18z M12 16v4 M8 20h8"), EYE("M2 12s4 -7 10 -7s10 7 10 7s-4 7 -10 7s-10 -7 -10 -7z M9 12a3 3 0 1 0 6 0a3 3 0 1 0 -6 0"),
    POINTER("M5 3l0 15l4 -4l3 7l2.5 -1l-3 -7l6 0z"), FULL("M4 9v-5h5 M15 4h5v5 M20 15v5h-5 M9 20h-5v-5"), TRASH("M4 7h16 M9 7v-3h6v3 M6 7l1 13h10l1 -13"),
}

@Composable fun Glyph(icon: Icon, size: Dp = 16.dp, color: Color = Ui.soft, stroke: Float = 2f, modifier: Modifier = Modifier) {
    val image = remember(icon, stroke) {
        ImageVector.Builder(icon.name, 24.dp, 24.dp, 24f, 24f).addPath(addPathNodes(icon.path), stroke = SolidColor(Color.Black),
            strokeLineWidth = stroke, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round).build()
    }
    Image(image, null, modifier.size(size), colorFilter = ColorFilter.tint(color))
}
