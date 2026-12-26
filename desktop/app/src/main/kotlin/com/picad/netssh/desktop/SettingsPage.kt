package com.picad.netssh.desktop

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.picad.netssh.*
import com.picad.netssh.terminal.openInBrowser

private const val SITE = "https://ismailahmedmv.github.io/netssh"
/** What the terminal can show. Another device may have saved a size outside of this. */
private val sizes = 11..20

@Composable fun SettingsPage(app: App, open: (String) -> Unit = ::openInBrowser) {
    val st = Vault.state.collectAsState().value.settings; val theme = themeNamed(st.theme); val size = st.fontSize.coerceIn(sizes); val scroll = rememberScrollState()
    fun set(f: (Settings) -> Settings) { app.save { Vault.update { it.copy(settings = f(it.settings)) } } }
    Column(Modifier.fillMaxSize(), Arrangement.spacedBy(18.dp)) {
        PageTitle("Settings")
        Box(Modifier.weight(1f)) {
            Column(Modifier.fillMaxWidth().verticalScroll(scroll), Arrangement.spacedBy(18.dp)) {
                SectionTitle("Terminal")
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), Arrangement.spacedBy(14.dp)) {
                        Txt("Theme")
                        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp)) { Themes.forEach { t -> ThemeTile(t, t == theme, Modifier.weight(1f)) { set { it.copy(theme = t.name) } } } }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Txt("Font size", Modifier.weight(1f))
                            IconBtn(Icon.MINIMIZE, "Smaller font", enabled = size > sizes.first) { set { it.copy(fontSize = size - 1) } }
                            Box(Modifier.width(36.dp), Alignment.Center) { Txt("$size", weight = FontWeight.SemiBold) }
                            IconBtn(Icon.PLUS, "Larger font", enabled = size < sizes.last) { set { it.copy(fontSize = size + 1) } }
                        }
                        Box(Modifier.fillMaxWidth().height(52.dp).clip(R8).background(Color(theme.bg)).then(if (theme.light) Modifier.border(1.dp, Ui.edge, R8) else Modifier).padding(horizontal = 14.dp), Alignment.CenterStart) {
                            Txt("admin@server:~$ df -h", size = size.sp, color = Color(theme.fg), mono = true, lines = 1)
                        }
                    }
                    Rule()
                    Box(Modifier.padding(horizontal = 16.dp)) { SwitchRow("Backspace sends Ctrl+H", st.backspaceCtrlH, "Turn this on if Backspace doesn't delete on a server.") { on -> set { it.copy(backspaceCtrlH = on) } } }
                }
                SectionTitle("About")
                Card(Modifier.fillMaxWidth()) {
                    Row(Modifier.fillMaxWidth().padding(16.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
                        Txt("NET SSH", weight = FontWeight.SemiBold)
                        Txt(System.getProperty("jpackage.app-version")?.let { "Version $it" } ?: "Development build", Modifier.weight(1f), 13.sp, Ui.muted)
                        TextBtn("Privacy policy", size = 13.sp) { open("$SITE/privacy.html") }; TextBtn("Support", size = 13.sp) { open("$SITE/support.html") }
                    }
                }
            }
            if (scroll.maxValue > 0) VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
        }
    }
}

@Composable private fun ThemeTile(t: Theme, on: Boolean, modifier: Modifier, pick: () -> Unit) {
    val s = source()
    Column(modifier.ring(s, color = Ui.ink).selectable(on, s, null, role = Role.RadioButton, onClick = pick), Arrangement.spacedBy(6.dp), Alignment.CenterHorizontally) {
        val shape = RoundedCornerShape(9.dp)
        val edge = if (on) Modifier.border(3.dp, Ui.accent, shape) else if (t.light) Modifier.border(1.dp, Ui.edge, shape) else Modifier
        Box(Modifier.fillMaxWidth().height(56.dp).clip(shape).background(Color(t.bg)).then(edge), Alignment.Center) { Txt("\$_", size = 15.sp, color = Color(t.fg), mono = true) }
        Txt(t.name, size = 12.sp, color = if (on) Ui.accent else Ui.muted, weight = if (on) FontWeight.SemiBold else FontWeight.Normal, lines = 1)
    }
}
