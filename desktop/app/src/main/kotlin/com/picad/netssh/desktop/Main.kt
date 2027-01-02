package com.picad.netssh.desktop

import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.*
import com.picad.netssh.*
import java.awt.Dimension
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import javax.imageio.ImageIO
import javax.swing.JOptionPane
import javax.swing.UIManager

/** Kept here because Java closes a file, and so gives up its lock, once nothing refers to it any more. */
internal var held: FileLock? = null
/** Two copies of the app would overwrite each other's vault. False: another one is running. Held until the program ends. */
internal fun lock(dir: File): Boolean { held = runCatching { RandomAccessFile(File(dir, "lock"), "rw").channel.tryLock() }.getOrNull() ?: return false; return true }

fun main() {
    val dir = AppDirs.dir
    if (!lock(dir)) {
        runCatching { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()) }
        JOptionPane.showMessageDialog(null, "NET SSH is already open.", "NET SSH", JOptionPane.INFORMATION_MESSAGE); return
    }
    Secrets.init(dir, protectorFor(dir)); Vault.init(dir); SyncCenter.init(dir)
    application(exitProcessOnExit = true) {
        val app = remember { App().also { HostKeys.asker = it.hostKeys } }
        AppWindow(app) { app.closeAll(); SyncCenter.close(); exitApplication() }
    }
}

@Composable fun AppWindow(app: App, quit: () -> Unit) {
    val room = remember { screenRoom() }
    val state = rememberWindowState(width = minOf(1280, room.width).dp, height = minOf(800, room.height).dp, position = WindowPosition(Alignment.Center))
    val icon = remember { App::class.java.getResourceAsStream("/icon.png")?.use { BitmapPainter(ImageIO.read(it).toComposeImageBitmap()) } }
    fun close() { if (app.tabs.any(app::busy)) app.quitting = true else quit() }
    Window(::close, state, title = "NET SSH", icon = icon, undecorated = true, onPreviewKeyEvent = { e ->
        e.type == KeyEventType.KeyDown && app.overlays.value == 0 && app.key(e.key.nativeKeyCode, e.isCtrlPressed && !e.isAltPressed, e.isShiftPressed)
    }) {
        LaunchedEffect(Unit) {
            window.minimumSize = Dimension(minOf(940, room.width), minOf(600, room.height))
            window.addWindowListener(object : WindowAdapter() {
                override fun windowActivated(e: WindowEvent) = SyncCenter.kick()
                override fun windowIconified(e: WindowEvent) { app.minimized = true }
                override fun windowDeiconified(e: WindowEvent) { app.minimized = false }
            })
            window.addWindowFocusListener(object : WindowAdapter() { override fun windowLostFocus(e: WindowEvent) = app.away() })
        }
        var before by remember { mutableStateOf<WindowPlacement?>(null) }
        LaunchedEffect(app.fullScreen) {
            if (app.fullScreen) { before = state.placement; state.placement = WindowPlacement.Fullscreen } else before?.let { state.placement = it; before = null }
        }
        LaunchedEffect(state.placement) { if (state.placement != WindowPlacement.Fullscreen && before != null) { before = null; app.fullScreen = false } }   // Windows can end it too
        Shell(app, WindowButtons(maximized = state.placement == WindowPlacement.Maximized, minimize = { state.isMinimized = true },
            maximize = { state.placement = if (state.placement == WindowPlacement.Maximized) WindowPlacement.Floating else { fitToScreen(window); WindowPlacement.Maximized } }, close = ::close), quit)
    }
}

/** The screen without the taskbar. A small laptop with a display scale of 150% has less room than the window wants. */
private fun screenRoom(): java.awt.Rectangle = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds

/** A window without a system frame would cover the taskbar when maximized. */
private fun fitToScreen(w: java.awt.Frame) {
    val gc = w.graphicsConfiguration ?: return; val b = gc.bounds; val i = w.toolkit.getScreenInsets(gc)
    w.maximizedBounds = java.awt.Rectangle(b.x + i.left, b.y + i.top, b.width - i.left - i.right, b.height - i.top - i.bottom)
}
