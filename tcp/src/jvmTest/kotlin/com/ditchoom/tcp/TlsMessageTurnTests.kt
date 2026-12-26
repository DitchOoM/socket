@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class, com.ditchoom.io.InternalIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.io.chunk.GatherSink
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.chunk.PendingWrite
import com.ditchoom.io.testkit.wait.handClock
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import javax.net.ssl.SSLContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration

/** A TLS message is several records, each a write of its own on the socket. While the socket has room, no caller is cancelled between two of them. */
class TlsMessageTurnTests {
    /** A socket with room for everything. */
    private class RoomySink : GatherSink {
        lateinit var writer: PackingWriter
        var records = 0

        override fun gather(
            first: PendingWrite,
            count: Int,
        ) {
            records += count
            first.buffer.position(first.buffer.limit())
            writer.gatherDone(first.unsent.toLong())
        }

        override fun takenCancelled() = Unit
    }

    @Test
    fun aWriterThatAlwaysFindsRoomIsNotCancelledInsideAMessage() =
        runTest {
            val peer = testServerTlsContext().createSSLEngine().also { it.useClientMode = false }
            val ours = SSLContext.getInstance("TLS").apply { init(null, arrayOf(TrustAll), null) }.createSSLEngine("localhost", 443)
            ours.useClientMode = true
            handshakeEngines(ours, peer)
            val sink = RoomySink()
            val writer = PackingWriter(sink) { cont, result -> cont.resumeWith(result) }.also { sink.writer = it }
            var cuts = 0
            val records =
                TlsRecords(
                    ours,
                    rawRead = { _, _ -> error("nothing is read") },
                    rawWrite = { from, _ -> writer.write(from) },
                    clock = handClock(),
                    bufferFactory = BufferFactory.managed(),
                    plaintexts = plaintextsOf(BufferFactory.managed()),
                    ciphertextBytes = 64 * 1024,
                    startAnswer = { error("nothing is answered") },
                    answerWithin = Duration.INFINITE,
                    onCut = { cuts++ },
                )
            var whole = 0
            val writing =
                launch {
                    repeat(MESSAGES) {
                        records.wrap(message(), Duration.INFINITE)
                        whole++
                    }
                }
            launch { writing.cancel() }.join()
            writing.join()
            assertEquals(0, cuts, "cut after $whole whole messages and ${sink.records} records, though the socket had room")
            assertEquals(MESSAGES, whole)
            assertEquals(MESSAGES * RECORDS_EACH, sink.records)
        }

    private fun message(): BaseJvmBuffer {
        val buffer = BufferFactory.managed().allocate((3 * 16 * 1024 + 1).bytes).unwrapFully() as BaseJvmBuffer
        buffer.position(buffer.limit())
        buffer.resetForRead()
        return buffer
    }

    private companion object {
        const val MESSAGES = 20
        const val RECORDS_EACH = 4
    }
}
