package com.picad.netssh

import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.subsystem.SubsystemFactory
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import kotlin.concurrent.thread
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The smallest SFTP server that can list one folder. */
private object OddSftp : SubsystemFactory {
    val files = listOf(".", "..", "plain.txt", "../../escape.txt", "/etc/escape.txt", "a/b", "a")
    override fun getName() = "sftp"
    override fun createSubsystem(c: ChannelSession): Command = object : Command {
        lateinit var inp: DataInputStream; lateinit var out: OutputStream; lateinit var exit: ExitCallback
        override fun setInputStream(i: InputStream) { inp = DataInputStream(i) }
        override fun setOutputStream(o: OutputStream) { out = o }
        override fun setErrorStream(e: OutputStream) {}
        override fun setExitCallback(c: ExitCallback) { exit = c }
        override fun destroy(c: ChannelSession) {}
        fun DataOutputStream.str(s: String) { val b = s.toByteArray(); writeInt(b.size); write(b) }
        fun answer(kind: Int, body: DataOutputStream.() -> Unit) {
            val b = ByteArrayOutputStream().also { DataOutputStream(it).apply(body) }.toByteArray()
            DataOutputStream(out).apply { writeInt(b.size + 1); write(kind); write(b); flush() }
        }
        override fun start(c: ChannelSession, env: Environment) { thread(isDaemon = true) { runCatching {
            var listed = false
            while (true) {
                val p = DataInputStream(ByteArray(inp.readInt()).also(inp::readFully).inputStream()); val kind = p.read(); val n = p.readInt()
                fun status(code: Int) = answer(101) { writeInt(n); writeInt(code); str(""); str("") }
                when (kind) {
                    1 -> answer(2) { writeInt(3) }                                                      // hello
                    11 -> { listed = false; answer(102) { writeInt(n); str("handle") } }                // open the folder
                    12 -> if (listed) status(1) else { listed = true; answer(104) { writeInt(n); writeInt(files.size); for (f in files) { str(f); str(f); writeInt(4); writeInt(0x81A4) } } }
                    4 -> status(0)
                    else -> status(8)
                }
            }
        }; exit.onExit(0) } }
    }
}

class SftpFilesTest : SshTestBase() {
    private val local: File = Files.createTempDirectory("local").toFile().also { d -> AutoCloseable { d.deleteRecursively() }.andClose() }

    @Test fun roundTrip() {
        val sv = server(); val f = SftpFiles.open(connected(saved(sv.host()))).andClose()
        val home = f.canonical(); val data = big(3_000_000); val src = File(local, "src.bin").apply { writeBytes(data) }
        f.mkdir(SftpFiles.join(home, "Zdir")); File(sv.home, "Zdir/x").writeText("x")
        val seen = mutableListOf<Long>(); val up = SftpFiles.join(home, "a file.bin")
        assertTrue(f.upload(src, up) { done, total -> seen += done; assertEquals(data.size.toLong(), total) })
        assertEquals(data.size.toLong(), seen.last()); assertEquals(seen.sorted(), seen)
        assertContentEquals(data, File(sv.home, "a file.bin").readBytes())
        val l = f.list(home); assertEquals(listOf("Zdir", "a file.bin"), l.map { it.name }); assertTrue(l[0].isDirectory)
        assertEquals(data.size.toLong(), l[1].size); assertTrue(System.currentTimeMillis() - l[1].modified in -5_000..60_000)

        val dst = File(local, "dst.bin").apply { writeText("old") }
        assertTrue(f.download(l[1].path, dst)); assertContentEquals(data, dst.readBytes())
        f.rename(up, SftpFiles.join(home, "b")); assertTrue(f.exists(SftpFiles.join(home, "b"))); assertFalse(f.exists(up))
        f.list(home).let { files ->
            assertTrue("empty" in assertFailsWith<SshError> { f.delete(files.first { it.name == "Zdir" }) }.message!!)
            File(sv.home, "Zdir/x").delete(); files.forEach(f::delete)
        }
        assertTrue(f.list(home).isEmpty())
    }

    @Test fun stoppedTransfersLeaveNothingBehind() {
        val sv = server(); val f = SftpFiles.open(connected(saved(sv.host()))).andClose(); val home = f.canonical()
        File(sv.home, "big").writeBytes(big(2_000_000)); val dst = File(local, "dst").apply { writeText("old") }
        var n = 0L
        assertFalse(f.download(SftpFiles.join(home, "big"), dst, { n > 100_000 }) { d, _ -> n = d })
        assertEquals("old", dst.readText()); assertEquals(listOf("dst"), local.list()!!.toList())
        n = 0
        assertFalse(f.upload(File(sv.home, "big"), SftpFiles.join(home, "new"), { n > 100_000 }) { d, _ -> n = d })
        assertFalse(File(sv.home, "new").exists())
        // The connection breaks half way.
        assertFailsWith<SshError> { f.download(SftpFiles.join(home, "big"), dst) { d, _ -> if (d > 100_000) sv.server.stop(true) } }
        assertEquals("old", dst.readText()); assertEquals(listOf("dst"), local.list()!!.toList())
    }

    @Test fun linksAndErrors() {
        val sv = server(); val f = SftpFiles.open(connected(saved(sv.host()))).andClose(); val home = f.canonical()
        File(sv.home, "dir").mkdir(); File(sv.home, "dir/keep").writeText("k")
        Files.createSymbolicLink(File(sv.home, "link").toPath(), java.nio.file.Path.of("dir")); Files.createSymbolicLink(File(sv.home, "broken").toPath(), java.nio.file.Path.of("nowhere"))
        val l = f.list(home).associateBy { it.name }
        assertTrue(l["link"]!!.isDirectory && l["link"]!!.isLink); assertFalse(l["broken"]!!.isDirectory)
        f.delete(l["link"]!!); assertTrue(File(sv.home, "dir/keep").exists()); assertFalse("link" in f.list(home).map { it.name })
        assertTrue("does not exist" in assertFailsWith<SshError> { f.download(SftpFiles.join(home, "nope"), File(local, "x")) }.message!!)
        assertTrue("Only files" in assertFailsWith<SshError> { f.upload(local, SftpFiles.join(home, "d")) }.message!!)
        assertFailsWith<SshError> { SftpFiles.open(SshSession(sv.host())) }
    }

    /** A hostile server can send any text as a file name. */
    @Test fun namesThatPointToOtherFoldersAreLeftOut() {
        val sv = server(); sv.server.subsystemFactories = listOf(OddSftp)
        val c = connected(saved(sv.host())).client!!
        assertTrue(c.newSFTPClient().use { s -> s.ls("/").any { it.name == "../../escape.txt" } }, "the SSH library passes such names on")
        assertEquals(listOf("a", "plain.txt"), SftpFiles.open(c).andClose().list("/").map { it.name })
    }

    @Test fun names() {
        assertEquals("/a", SftpFiles.join("/", "a")); assertEquals("/a/b", SftpFiles.join("/a", "b"))
        assertEquals("/", SftpFiles.parent("/a")); assertEquals("/a", SftpFiles.parent("/a/b/")); assertEquals("/", SftpFiles.parent("/"))
        for (bad in listOf("", "..", "a/b")) assertFailsWith<SshError> { SftpFiles.join("/", bad) }
        assertEquals(".._evil_.txt", SftpFiles.localName("..\\evil?.txt")); assertEquals("_CON.txt", SftpFiles.localName("CON.txt"))
        assertEquals("file", SftpFiles.localName("..")); assertEquals("console", SftpFiles.localName("console"))
    }
}
