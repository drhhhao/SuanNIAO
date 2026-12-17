package dev.suanniao

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class LinkServiceHelperTest {
    @Test
    fun mergeRescuedTextAppliesAtomicBackspacesAndEmojiBoundaries() {
        assertEquals(
            "测试一下",
            LinkService.mergeRescuedText(listOf(0 to "策试", 2 to "测试", 0 to "一下")),
        )
        // Emoji surrogate pair should be deleted as 1 code point, not split
        assertEquals(
            "你好",
            LinkService.mergeRescuedText(listOf(0 to "你好😀", 1 to "")),
        )
        // Delete count larger than buffer should clamp cleanly without crashing
        assertEquals(
            "新句",
            LinkService.mergeRescuedText(listOf(0 to "旧", 5 to "新句")),
        )
    }

    @Test
    fun computeBackoffSlowsDownWhenScreenOffAndStaysFastWhenScreenOn() {
        assertEquals(1000L to 2000L, LinkService.computeBackoff(1000L, screenOn = true))
        assertEquals(8000L to 10_000L, LinkService.computeBackoff(8000L, screenOn = true))
        assertEquals(10_000L to 10_000L, LinkService.computeBackoff(10_000L, screenOn = true))
        // After busy backoff (30s) when screen is on, waits 30s then returns to 10s cap
        assertEquals(30_000L to 10_000L, LinkService.computeBackoff(30_000L, screenOn = true))

        // Screen off jumps to 60s and doubles up to 5 minutes
        assertEquals(60_000L to 120_000L, LinkService.computeBackoff(1000L, screenOn = false))
        assertEquals(120_000L to 240_000L, LinkService.computeBackoff(120_000L, screenOn = false))
        assertEquals(240_000L to 300_000L, LinkService.computeBackoff(240_000L, screenOn = false))
        assertEquals(300_000L to 300_000L, LinkService.computeBackoff(300_000L, screenOn = false))
    }

    @Test
    fun connCloseOnFullQueueNeverLosesItemsAndWakesWriter() {
        repeat(20) {
            val conn = LinkService.Conn(true, Closeable {}, ByteArrayInputStream(ByteArray(0)), ByteArrayOutputStream())
            for (i in 0 until 512) {
                assertTrue("item $i should enqueue", conn.enqueue(LinkService.Queued("line-$i", text = "$i")))
            }
            // 513th item fails while queue is full
            assertFalse(conn.enqueue(LinkService.Queued("overflow", text = "x")))

            // Close concurrently from 4 threads while writer pops one item and drains the rest
            val start = CountDownLatch(1)
            val closers = (0 until 4).map {
                thread {
                    start.await()
                    conn.close()
                }
            }
            val rescued = ArrayList<LinkService.Queued>()
            val writerDone = CountDownLatch(1)
            thread {
                start.await()
                val item = conn.queue.take()
                if (item is LinkService.Queued) rescued.add(item)
                rescued.addAll(conn.drainUnsent())
                rescued.sortBy { it.seq }
                writerDone.countDown()
            }
            start.countDown()
            assertTrue("writer should wake and finish promptly", writerDone.await(3, TimeUnit.SECONDS))
            closers.forEach { it.join(3000) }

            assertFalse(conn.enqueue(LinkService.Queued("after-close", text = "z")))
            assertEquals(512, rescued.size)
            for (i in 0 until 512) {
                assertEquals("$i", rescued[i].text)
            }
        }
    }

    @Test
    fun connCloseOnEmptyQueueWakesBlockedWriter() {
        val conn = LinkService.Conn(false, Closeable {}, ByteArrayInputStream(ByteArray(0)), ByteArrayOutputStream())
        val done = CountDownLatch(1)
        val writer = thread {
            val item = conn.queue.take()
            assertTrue(item === LinkService.Conn.STOP)
            done.countDown()
        }
        Thread.sleep(30)
        conn.close(intentional = true)
        assertTrue("blocked writer must wake on STOP", done.await(3, TimeUnit.SECONDS))
        assertTrue(conn.intentionalClose)
        writer.join(3000)
    }
}
