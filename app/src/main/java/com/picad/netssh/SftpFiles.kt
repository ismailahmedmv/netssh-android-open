package com.picad.netssh

import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.OpenMode
import net.schmizz.sshj.sftp.Response.StatusCode
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.sftp.SFTPException
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.EnumSet

/** [isDirectory] is also true for a link to a folder. [modified] is in milliseconds, 0 if unknown. */
data class RemoteFile(val name: String, val path: String, val isDirectory: Boolean, val isLink: Boolean, val size: Long, val modified: Long)

/** Files on the server. Every call blocks, so use a background thread. Failures are [SshError] with a sentence for the user. */
class SftpFiles private constructor(private val sftp: SFTPClient) : Closeable {
    companion object {
        fun open(session: SshSession): SftpFiles = open(session.client ?: throw SshError("Not connected."))
        internal fun open(client: SSHClient) = SftpFiles(friendly("The server does not offer SFTP") { client.newSFTPClient() })

        fun join(dir: String, name: String): String {
            if (name.isBlank() || name == "." || name == ".." || '/' in name || '\u0000' in name) throw SshError("\"$name\" is not a valid name.")
            return dir.trimEnd('/') + "/" + name
        }
        fun parent(path: String): String = path.trimEnd('/').substringBeforeLast('/', "").ifEmpty { "/" }

        /** A server's file name made safe to save on Windows: no folders, no forbidden characters or device names. */
        fun localName(name: String): String {
            val n = name.map { if (it < ' ' || it in "<>:\"/\\|?*") '_' else it }.joinToString("").trimEnd('.', ' ').ifEmpty { "file" }
            return if (Regex("(?i)(con|prn|aux|nul|com[0-9¹²³]|lpt[0-9¹²³])( *\\..*)?").matches(n)) "_$n" else n
        }

        private fun <T> friendly(what: String, block: () -> T): T = try { block() } catch (e: SshError) { throw e } catch (e: Exception) {
            val why = if (e is AccessDeniedException) "access to ${e.file} was denied on this device." else when ((e as? SFTPException)?.statusCode) {
                StatusCode.NO_SUCH_FILE, StatusCode.NO_SUCH_PATH -> "it does not exist."
                StatusCode.PERMISSION_DENIED, StatusCode.WRITE_PROTECT -> "permission denied."
                StatusCode.FILE_ALREADY_EXISTS -> "the name is already in use."
                StatusCode.DIR_NOT_EMPTY -> "the folder is not empty."
                StatusCode.NO_SPACE_ON_FILESYSTEM, StatusCode.QUOTA_EXCEEDED -> "the server's disk is full."
                else -> friendlySshError(e).let { if (it == "Failure") "the server refused." else it }
            }
            throw SshError("$what: $why", e)
        }
    }

    /** The full path; "." is the home folder. */
    fun canonical(path: String = "."): String = friendly("Could not open $path") { sftp.canonicalize(path) }
    fun exists(path: String): Boolean = friendly("Could not check $path") { sftp.statExistence(path) != null }

    /** Folders first, then by name. */
    fun list(path: String): List<RemoteFile> = friendly("Could not open $path") {
        sftp.ls(path).filter { it.name != "." && it.name != ".." && '/' !in it.name }.map { f ->
            val link = f.attributes.type == FileMode.Type.SYMLINK
            val a = if (link) runCatching { sftp.stat(f.path) }.getOrDefault(f.attributes) else f.attributes   // a broken link stays a file
            RemoteFile(f.name, f.path, a.type == FileMode.Type.DIRECTORY, link, a.size, a.mtime * 1000)
        }.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }, { it.name }))
    }

    /** Sends [local] to the full path [remote], replacing what is there. [progress] gets (bytes done, total). False: [cancelled] said stop.
     *  A new file that didn't arrive whole is removed again. An existing one is written in place, to keep its owner, permissions and links,
     *  so stopping leaves it cut short: warn before cancelling a replacement. */
    fun upload(local: File, remote: String, cancelled: () -> Boolean = { false }, progress: (Long, Long) -> Unit = { _, _ -> }): Boolean {
        if (!local.isFile) throw SshError("${local.name} is not a file. Only files can be uploaded.")
        return upload({ local.inputStream() }, local.length(), remote, cancelled, progress)
    }
    /** The same for anything that can be read. [total] is only for [progress]. */
    fun upload(open: () -> InputStream, total: Long, remote: String, cancelled: () -> Boolean = { false }, progress: (Long, Long) -> Unit = { _, _ -> }): Boolean = friendly("Could not upload ${remote.substringAfterLast('/')}") {
        val isNew = sftp.statExistence(remote) == null
        var opened = false; var whole = false
        try {
            open().use { from ->
                sftp.open(remote, EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.TRUNC)).use { rf ->
                    opened = true; whole = rf.RemoteFileOutputStream(0, 16).use { copy(from, it, total, cancelled, progress) }
                }
            }
        } finally { if (opened && !whole && isNew) runCatching { sftp.rm(remote) } }
        whole
    }

    /** Fetches [remote] into [local], replacing it only once everything has arrived. [progress] gets (bytes done, total). False: [cancelled] said stop. */
    fun download(remote: String, local: File, cancelled: () -> Boolean = { false }, progress: (Long, Long) -> Unit = { _, _ -> }): Boolean = friendly("Could not download ${remote.substringAfterLast('/')}") {
        if (local.isDirectory) throw SshError("${local.name} is a folder on this device.")
        val part = File.createTempFile("netssh-", ".part", local.absoluteFile.parentFile)
        try {
            val whole = sftp.open(remote).use { rf ->
                val total = rf.length()
                part.outputStream().use { to -> rf.ReadAheadRemoteFileInputStream(16).use { copy(it, to, total, cancelled, progress) } }
            }
            if (whole) Files.move(part.toPath(), local.toPath(), REPLACE_EXISTING)
            whole
        } finally { part.delete() }
    }

    private fun copy(from: InputStream, to: OutputStream, total: Long, cancelled: () -> Boolean, progress: (Long, Long) -> Unit): Boolean {
        val buf = ByteArray(32_768); var done = 0L
        progress(0, total)
        while (true) {
            if (cancelled()) return false
            val n = from.read(buf); if (n < 0) return true
            to.write(buf, 0, n); done += n; progress(done, total)
        }
    }

    fun mkdir(path: String) = friendly("Could not create the folder") { sftp.mkdir(path) }
    fun rename(from: String, to: String) = friendly("Could not rename") { sftp.rename(from, to) }
    /** A file, a link (never what it points to) or an empty folder. */
    fun delete(f: RemoteFile) = friendly("Could not delete ${f.name}" + if (f.isDirectory && !f.isLink) " (only empty folders can be deleted)" else "") {
        if (f.isDirectory && !f.isLink) sftp.rmdir(f.path) else sftp.rm(f.path)
    }
    override fun close() { runCatching { sftp.close() } }
}
