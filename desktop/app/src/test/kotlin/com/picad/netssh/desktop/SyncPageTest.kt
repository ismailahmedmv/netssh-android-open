package com.picad.netssh.desktop

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import com.picad.netssh.SyncCenter.Device
import com.picad.netssh.SyncCenter.Need
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class SyncPageTest : PageTest() {
    private val now = System.currentTimeMillis(); private val min = 60_000L; private val day = 24 * 60 * min
    private val devices = listOf(Device("DESKTOP-1", "windows", now, true), Device("Pixel 8 Pro", "android", now - 2 * min, false), Device("iPhone", "ios", now - day, false), Device("MacBook\u0007", "macos", now - 3 * day, false))
    private val synced = SyncState(connected = true, lastSync = now - 2 * min, devices = devices, status = "Up to date: 14 items on 4 devices.", now = now)
    private var state by mutableStateOf(SyncState(now = now))
    private val done = mutableListOf<String>()
    private val actions = SyncActions({ done += "connect" }, { done += "cancel" }, { done += "disconnect" }, { done += "submit $it" }, { done += "auto $it" }, { done += "sync" }, { done += "forget" })
    private fun view(first: SyncState, test: DesktopComposeUiTest.() -> Unit) { state = first; page({ SyncView(state, actions) }, test) }
    private fun DesktopComposeUiTest.see(s: SyncState) { state = s; waitForIdle() }
    private fun DesktopComposeUiTest.button(text: String) = onNode(hasText(text) and hasClickAction())

    @Test fun connecting() = view(SyncState(now = now, configured = false)) {
        onNodeWithText("Google Drive isn't available in this version.").assertExists(); onAllNodes(hasClickAction()).assertCountEquals(0); shot("sync-unavailable")
        see(SyncState(now = now)); shot("sync-start"); button("Connect Google Drive").performClick()
        onNodeWithText("Last synced").assertDoesNotExist(); onNodeWithText("YOUR DEVICES").assertDoesNotExist()
        see(SyncState(now = now, connecting = true)); button("Connect Google Drive").assertDoesNotExist(); shot("sync-connecting"); button("Cancel").performClick()
        // Google no longer takes the sign-in: the message, and the way back.
        see(SyncState(now = now, problem = true, status = "Google Drive needs you to connect again.", lastSync = now)); onNodeWithText("Google Drive needs you to connect again.").assertExists(); shot("sync-again"); button("Connect Google Drive").performClick()
        assertEquals(listOf("connect", "cancel", "connect"), done)
    }

    @Test fun connected() = view(synced) {
        shot("sync-connected")
        onNodeWithText("This PC (Windows)").assertExists(); onNodeWithText("MacBook?").assertExists(); onNodeWithText("Enter sync password").assertDoesNotExist()
        button("Sync now").performClick(); onNode(isToggleable()).assertIsOn().performClick(); assertEquals(listOf("sync", "auto false"), done); done.clear()
        button("Disconnect").performClick(); assertEquals(emptyList(), done); shot("sync-disconnect"); onAllNodesWithText("Cancel")[0].performClick(); assertEquals(emptyList(), done)
        button("Disconnect").performClick(); onAllNodesWithText("Disconnect")[1].performClick(); assertEquals(listOf("disconnect"), done); done.clear()
        button("Forget sync password on this PC").performClick(); assertEquals(emptyList(), done); button("Forget").performClick(); assertEquals(listOf("forget"), done)
        see(synced.copy(busy = true)); button("Syncing…").assertIsNotEnabled(); button("Disconnect").assertIsNotEnabled(); button("Forget sync password on this PC").assertIsNotEnabled()
        see(synced.copy(paused = true, problem = true, status = "Sync paused: it would delete 12 of your 14 items on all your devices.")); onNodeWithText("Sync paused", true).assertExists(); shot("sync-paused")
    }

    /** Neither Enter nor Esc may answer it. */
    @Test fun deletingMostAsks() = page({ SyncView(state, actions); SyncDeleteQuestion(12, 14, { done += "keep" }, { done += "delete" }) }) {
        see(synced.copy(paused = true, problem = true, status = "Sync paused: it would delete 12 of your 14 items on all your devices."))
        val title = onNodeWithText("This sync would delete 12 of your 14 items"); title.assertExists(); shot("sync-delete")
        val dialog = onNode(isDialog()); for (k in listOf(androidx.compose.ui.input.key.Key.Enter, androidx.compose.ui.input.key.Key.Escape)) dialog.performKeyInput { pressKey(k) }
        assertEquals(emptyList(), done); title.assertExists()
        button("Keep my vault").performClick(); button("Delete them everywhere").performClick(); assertEquals(listOf("keep", "delete"), done)
        see(synced.copy(status = "12 items put back on this device. Nothing was deleted anywhere.")); shot("sync-kept")
    }

    @Test fun entering() = view(synced.copy(need = Need.ENTER, status = "", devices = emptyList(), lastSync = null)) {
        shot("sync-enter"); val field = onNodeWithContentDescription("Sync password")
        button("Sync now").assertIsNotEnabled(); button("Unlock and sync").performClick(); onNodeWithText("Enter the sync password.").assertExists(); assertEquals(emptyList(), done)
        field.performTextInput(" my pass "); field.performKeyInput { pressKey(androidx.compose.ui.input.key.Key.Enter) }; assertEquals(listOf("submit  my pass "), done)
        see(state.copy(busy = true)); button("Syncing…").apply { onAllNodes(hasText("Syncing…"))[0].assertIsNotEnabled() }
        see(state.copy(busy = false, problem = true, status = "That's not the sync password for this vault.")); onNodeWithText("That's not the sync password for this vault.").assertExists(); shot("sync-wrong")
        field.performTextInput("x"); button("Unlock and sync").performClick(); assertEquals(2, done.size)
    }

    @Test fun creating() = view(synced.copy(need = Need.CREATE, status = "", devices = emptyList(), lastSync = null)) {
        val first = onNodeWithContentDescription("Sync password (at least 8 characters)"); val second = onNodeWithContentDescription("Repeat the password"); val enter = androidx.compose.ui.input.key.Key.Enter
        first.performTextInput("short"); first.performKeyInput { pressKey(enter) }; onNodeWithText("Use at least 8 characters.").assertExists()
        first.performTextInput("er pass"); first.performKeyInput { pressKey(enter) }; second.assertIsFocused(); second.performTextInput("other"); second.performKeyInput { pressKey(enter) }
        onNodeWithText("The passwords don't match.").assertExists(); shot("sync-create"); assertEquals(emptyList(), done)
        second.performTextReplacement("shorter pass"); button("Create and sync").performClick(); assertEquals(listOf("submit shorter pass"), done)
    }

    /** The real page, with or without a Google client in this build, and nothing connected. */
    @Test fun wired() = page({ Column { SyncPage(app) } }) {
        onNodeWithText(if (com.picad.netssh.GoogleDrive.configured) "Connect Google Drive" else "Google Drive isn't available in this version.").assertExists(); onNodeWithText("Last synced").assertDoesNotExist()
    }

    @Test fun small() = page({ Box(Modifier.size(651.dp, 508.dp)) { SyncView(synced.copy(need = Need.ENTER), actions) } }) { shot("sync-small") }

    @Test fun card() {
        var opened = 0
        page({ Column(Modifier.width(204.dp), Arrangement.spacedBy(8.dp)) { SyncCardView(state) { opened++ } } }) {
            onAllNodes(hasClickAction()).assertCountEquals(0)
            fun title(s: SyncState, text: String) { see(s); onNodeWithText(text, true).assertExists() }
            title(synced, "Synced 2 min ago"); onNodeWithText("Google Drive · 4 devices", true).assertExists(); shot("sync-card"); button("Synced 2 min ago").performClick(); assertEquals(1, opened)
            title(synced.copy(now = synced.lastSync!!), "Synced just now"); title(synced.copy(busy = true), "Syncing…"); title(synced.copy(need = Need.ENTER), "Enter sync password")
            title(synced.copy(need = Need.CREATE), "Create sync password"); title(synced.copy(paused = true), "Sync paused"); title(synced.copy(lastSync = null), "Not synced yet")
        }
    }
}
