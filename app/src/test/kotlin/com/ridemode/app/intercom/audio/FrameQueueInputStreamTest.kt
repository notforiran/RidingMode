package com.ridemode.app.intercom.audio

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameQueueInputStreamTest {

    @Test
    fun survivesMultipleProducerThreadsAndClosesCleanly() {
        val stream = FrameQueueInputStream(capacityFrames = 16)
        val t1 = Thread { stream.offerFrame(byteArrayOf(1, 2, 3)) }
        t1.start()
        t1.join()

        // Second producer thread after first thread has exited must NOT trigger write-end-dead error
        val t2 = Thread { stream.offerFrame(byteArrayOf(4, 5, 6, 7)) }
        t2.start()
        t2.join()

        val buf = ByteArray(2)
        val out = ByteArrayOutputStream()
        val reader = Thread {
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
        }
        reader.start()
        Thread.sleep(60L)
        stream.close()
        reader.join(1_000L)

        assertFalse(reader.isAlive)
        assertTrue(stream.isClosed())
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7), out.toByteArray())
    }

    @Test
    fun dropsOldestFramesOnOverflowInsteadOfBlocking() {
        val stream = FrameQueueInputStream(capacityFrames = 2)
        assertTrue(stream.offerFrame(byteArrayOf(10)))
        assertTrue(stream.offerFrame(byteArrayOf(20)))
        assertTrue(stream.offerFrame(byteArrayOf(30))) // evicts 10

        assertEquals(20, stream.read())
        assertEquals(30, stream.read())
        stream.close()
        assertEquals(-1, stream.read())
    }

    @Test
    fun coalescesMultipleQueuedFramesIntoSingleRead() {
        val stream = FrameQueueInputStream(capacityFrames = 8)
        assertTrue(stream.offerFrame(byteArrayOf(1, 2, 3)))
        assertTrue(stream.offerFrame(byteArrayOf(4, 5)))
        assertTrue(stream.offerFrame(byteArrayOf(6, 7, 8, 9)))

        val buf = ByteArray(16)
        val n = stream.read(buf, 0, buf.size)
        assertEquals(9, n)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9), buf.copyOf(n))
        stream.close()
    }
}
