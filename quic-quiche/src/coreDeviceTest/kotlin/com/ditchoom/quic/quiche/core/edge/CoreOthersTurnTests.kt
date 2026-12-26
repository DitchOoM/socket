package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.io.writeFully
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.quiche.QuicByteStream
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.write
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/** A stream whose queue has room, or whose bytes are there, shares its caller's thread with the coroutines beside it. */
class CoreOthersTurnTests {
    @Test
    fun aStreamsWriterThatAlwaysFindsRoomGivesItsThreadUp() =
        onAConnection { connection ->
            val (stream, _) = connection.public().open().fold({ it }, { fail("no stream was opened: $it") })
            stream.write(filled(1), SendEnd.More).fold({ }, { fail("$it") })
            val message = filled(1)
            var writes = 0
            val writer =
                launch {
                    // 1000 bytes: a stream's queue always has room for them.
                    while (writes < CALLS) {
                        message.position(0)
                        stream.write(message, SendEnd.More).fold({ }, { fail("$it") })
                        writes++
                    }
                }
            while (writes == 0) yield()
            assertTrue(writes < CALLS, "the writer kept its thread for all of its $writes writes")
            writer.cancelAndJoin()
        }

    @Test
    fun aStreamsReaderThatAlwaysFindsBytesGivesItsThreadUp() =
        onAStream { stream ->
            stream.writeFully(filled(TOTAL), 30.seconds)
            var reads = 0
            var received = 0
            var most = 0
            var last = 0
            val reader =
                launch {
                    while (received < TOTAL) {
                        val got = stream.read(30.seconds).bufferOrNull() ?: fail("the echo ended after $received of $TOTAL bytes")
                        received += got.remaining()
                        got.freeIfNeeded()
                        reads++
                    }
                }
            while (received < TOTAL) {
                most = maxOf(most, reads - last)
                last = reads
                yield()
            }
            reader.join()
            assertTrue(most <= 64, "$most reads in a row with no turn for the others, of $reads")
        }

    private fun filled(size: Int) =
        BufferFactory.deterministic().allocate(size.bytes).apply {
            repeat(size) { writeByte(it.toByte()) }
            resetForRead()
        }

    private fun onAStream(body: suspend CoroutineScope.(QuicByteStream) -> Unit) = onAConnection { body(it.openStream()) }

    private fun onAConnection(body: suspend CoroutineScope.(CoreConnection) -> Unit) =
        recordedBlocking {
            skipOnMissingNativeLib(CoreOthersTurnTests::class) {
                withEchoServer(realClock) { port ->
                    val client = connectCore(realClock, port, factory = BufferFactory.deterministic(), loops = realClock.loops)
                    withContext(Dispatchers.Default.limitedParallelism(1)) { body(client.connection) }
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    private companion object {
        const val CALLS = 1000
        const val TOTAL = 256 * 1024
    }
}
