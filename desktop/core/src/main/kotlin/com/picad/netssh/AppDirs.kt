package com.picad.netssh

import java.io.File
import java.io.FileOutputStream
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** Where the app keeps its files, and what this computer is called. */
object AppDirs {
    val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows")

    /** %LOCALAPPDATA%\NET SSH on Windows, ~/.local/share/netssh elsewhere. Created if missing. */
    val dir: File get() = path().apply { mkdirs() }

    internal fun path(windows: Boolean = isWindows, env: (String) -> String? = System::getenv, home: String = System.getProperty("user.home")): File =
        if (windows) File(env("LOCALAPPDATA")?.ifBlank { null } ?: "$home/AppData/Local", "NET SSH")
        else File(home, ".local/share/netssh")

    /** Shown in "Your devices" on the other devices. */
    val computerName: String get() = System.getenv("COMPUTERNAME")?.ifBlank { null }
        ?: runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrNull()?.ifBlank { null } ?: "Computer"
}

/** Writes to a temporary file, then swaps it in, so a crash leaves the old file or the new one, never half of one. */
internal fun writeAtomic(file: File, text: String) {
    val tmp = File(file.parentFile, file.name + ".tmp")
    FileOutputStream(tmp).use { it.write(text.toByteArray()); it.fd.sync() }
    for (attempt in 1..5) try { Files.move(tmp.toPath(), file.toPath(), REPLACE_EXISTING, ATOMIC_MOVE); return }
    catch (e: AccessDeniedException) { if (attempt == 5) throw e; Thread.sleep(40L * attempt) }   // a virus scanner can hold the file for a moment
}
