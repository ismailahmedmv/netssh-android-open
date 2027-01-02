package com.picad.netssh.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import com.picad.netssh.*
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.BeforeTest

/** An [App] that only remembers what it was asked to connect to. */
class TestApp : App() {
    val connected = mutableListOf<Pair<Host, Side>>()
    override fun connect(host: Host, side: Side) { connected += host to side }
    /** Whether a desktop really opens. */
    var desktops = false
    override fun openDesktop(host: Host) { if (desktops) super.openDesktop(host) }
}

/** Shows one page without a window or a display, on an empty vault in a temporary folder. With NETSSH_SHOTS set, [shot] saves a picture. */
@OptIn(ExperimentalTestApi::class)
abstract class PageTest {
    protected val dir: File = Files.createTempDirectory("netssh-page").toFile()
    protected lateinit var app: TestApp

    @BeforeTest fun open() { Secrets.init(dir, protectorFor(dir)); Vault.init(dir); app = TestApp() }
    @AfterTest fun clean() { dir.deleteRecursively() }

    protected fun page(content: @Composable () -> Unit, test: DesktopComposeUiTest.() -> Unit) = runDesktopComposeUiTest(1048, 756) {
        setContent { CompositionLocalProvider(LocalOverlays provides app.overlays) { Box(Modifier.fillMaxSize().background(Ui.page).padding(horizontal = 28.dp, vertical = 24.dp)) { content() } } }
        waitForIdle(); test()
    }

    protected fun DesktopComposeUiTest.shot(name: String) {
        val to = System.getenv("NETSSH_SHOTS") ?: return
        waitForIdle(); File(to).mkdirs(); ImageIO.write(captureToImage().toAwtImage(), "png", File(to, "$name.png"))
    }
}
