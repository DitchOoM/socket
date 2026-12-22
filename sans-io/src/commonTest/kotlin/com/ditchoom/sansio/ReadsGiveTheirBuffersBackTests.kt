package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.buffer.writeText
import com.ditchoom.outcome.PeerReason
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * What reads a pooled buffer without owning it gives its pool back whole: a view made to read leaves no share of the run held. Each test
 * hands a read a buffer from a counting pool, frees the buffer as its owner, and asks the pool for what is still out.
 */
class ReadsGiveTheirBuffersBackTests {
    private val pool = BufferPool(threadingMode = ThreadingMode.MultiThreaded, defaultBufferSize = 4.KiB)

    private fun held(): Long = pool.stats().let { it.poolMisses - it.currentPoolSize }

    private fun pooled(text: String): PlatformBuffer {
        val b = pool.allocate(4.KiB)
        b.writeText(text)
        b.resetForRead()
        return b
    }

    @Test
    fun overwritingSecretsInAPooledBufferLeavesItsRunFree() {
        val source = pooled("x=tok3n-Zk3PqW9x&y=1")
        val result = Secrets.of("tok3n-Zk3PqW9x").overwriteIn(source, BufferFactory.managed())
        result.content.freeNativeMemory()
        source.freeNativeMemory()
        assertEquals(0L, held())
    }

    @Test
    fun readingAPeersReasonFromAPooledBufferLeavesItsRunFree() {
        val source = pooled("going away")
        assertIs<PeerReason.Text>(peerReasonOf(source))
        source.freeNativeMemory()
        assertEquals(0L, held())
    }

    @Test
    fun readingARecordingFileFromAPooledBufferLeavesItsRunFree() {
        val head =
            "socket-recording v6 REAL-BYTES do not share\nbegan unknown\nconnections 1\nconnection x/1 unknown\n" +
                "facts 0 bytes 0\ncut none\n---\n"
        val plain = BufferFactory.managed().allocate((head.length + 16).bytes)
        plain.writeText(head)
        var hash = RecordingWriter.FNV_BASIS
        for (i in 0 until plain.position()) hash = RecordingWriter.fold(hash, plain[i].toInt())
        for (i in 0 until 8) plain.writeByte(((hash ushr (8 * i)) and 0xff).toByte())
        plain.writeText("END\n")
        plain.resetForRead()
        val file = pool.allocate(plain.remaining().bytes)
        file.write(plain)
        file.resetForRead()
        val back = RecordingFile.read(file, BufferFactory.managed())
        if (back is ReadBack.Replayable) back.release()
        file.freeNativeMemory()
        assertEquals(0L, held())
    }
}
