package com.picad.netssh

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class OutputFeedTest {
    /** Stands in for the main thread. */
    private val tasks = java.util.concurrent.LinkedBlockingQueue<() -> Unit>()

    @Test fun everythingArrivesInOrderAndInSmallPieces() {
        val main = Executors.newSingleThreadExecutor(); val seen = ByteArrayOutputStream(); var largest = 0
        val feed = OutputFeed(limit = 100_000, post = { main.execute(it) }) { seen.write(it); largest = maxOf(largest, it.size) }
        val sent = ByteArray(5_000_000) { (it * 31 + it / 997).toByte() }
        var at = 0; while (at < sent.size) { val n = minOf(8192, sent.size - at); feed.put(sent.copyOfRange(at, at + n)); at += n }
        val end = System.nanoTime() + 10_000_000_000; while (seen.size() < sent.size && System.nanoTime() < end) Thread.sleep(5)
        main.shutdown(); main.awaitTermination(5, TimeUnit.SECONDS)
        assertArrayEquals(sent, seen.toByteArray()); assertTrue(largest <= 32 * 1024)
    }

    @Test fun theConnectionWaitsForASlowScreen() {
        val feed = OutputFeed(limit = 10_000, post = { tasks += it }) { }
        val t = thread(isDaemon = true) { repeat(100) { feed.put(ByteArray(1000)) } }
        t.join(300); assertTrue("must wait: nothing was drawn", t.isAlive)
        feed.put("the app's own lines never wait".toByteArray(), wait = false)
        assertEquals("only one piece of work waits for the main thread", 1, tasks.size)
        val end = System.nanoTime() + 5_000_000_000; while (t.isAlive && System.nanoTime() < end) tasks.poll(50, TimeUnit.MILLISECONDS)?.invoke()
        assertFalse(t.isAlive)
    }

    @Test fun closingFreesAWaitingConnection() {
        val feed = OutputFeed(limit = 1000, post = { tasks += it }) { }
        val t = thread(isDaemon = true) { repeat(10) { feed.put(ByteArray(1000)) } }
        t.join(200); assertTrue(t.isAlive); feed.end(); t.join(2000); assertFalse(t.isAlive)
    }

    @Test fun snippetVariables() {
        val s = Snippet(name = "x", script = "ssh {{user}}@{{host}} -l {{user}}\r\necho {{ not one }}")
        assertEquals(listOf("user", "host"), s.variables)
        assertEquals("ssh a@b -l a\necho {{ not one }}\n", s.filled(mapOf("user" to "a", "host" to "b")))
    }
}
