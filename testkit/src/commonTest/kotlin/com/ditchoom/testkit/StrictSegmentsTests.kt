@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.ReleasedWhileInUse
import com.ditchoom.buffer.StrictBorrows
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.buffer.pool.forEachRunInPlace
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The testkit's strict mode for borrowed bytes: a value never closed fails the test with the stack that opened it, a close
 * that races a read on another thread fails it (where, without the mode, the read takes released bytes and passes), and a
 * test that closes what it opened passes untouched.
 */
@OptIn(InternalBufferApi::class)
class StrictSegmentsTests {
    private fun segments(length: Int): ByteSegments {
        val chunk = BufferFactory.managed().allocate(length.bytes)
        repeat(length) { chunk.writeByte((it + 1).toByte()) }
        chunk.resetForRead()
        return byteSegmentsOfChunk(chunk)
    }

    private fun openAndForget(): ByteSegments = segments(3)

    @Test
    fun aValueNeverClosedFailsTheTestWithWhereItWasOpened() =
        runTest {
            var forgotten: ByteSegments? = null
            val failure =
                assertFailsWith<StrictSegmentsError> {
                    strictSegments {
                        segments(2).close()
                        forgotten = openAndForget()
                    }
                }
            assertEquals(1, failure.leaked.size, failure.message)
            assertTrue(
                failure.leaked
                    .single()
                    .stackTraceToString()
                    .contains("openAndForget"),
                failure.leaked.single().stackTraceToString(),
            )
            assertFalse(StrictBorrows.enabled, "strict mode ends with the block")
            forgotten?.close()
        }

    @Test
    fun aTestThatClosesWhatItOpenedPassesAndReturnsItsValue() =
        runTest {
            val sum =
                strictSegments {
                    val value = segments(4)
                    var sum = 0
                    value.forEachRunInPlace { while (it.hasRemaining()) sum += it.readByte() }
                    value.close()
                    sum
                }
            assertEquals(1 + 2 + 3 + 4, sum)
        }

    /** The reader holds a run, a close lands from another thread, then the reader reads: the order forced, not timed. */
    private suspend fun readRacingAClose(): Throwable? {
        val value = segments(4)
        val holding = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        return withContext(Dispatchers.Default) {
            val closer =
                async {
                    holding.await()
                    runCatching { value.close() }.exceptionOrNull().also { closed.complete(Unit) }
                }
            value.forEachRunInPlace { run ->
                holding.complete(Unit)
                closed.await()
                while (run.hasRemaining()) run.readByte()
            }
            closer.await()
        }
    }

    @Test
    fun withoutStrictModeACloseRacingAReadPassesUnnoticed() =
        runTest {
            assertEquals(null, readRacingAClose())
        }

    @Test
    fun aCloseRacingAReadFailsTheTest() =
        runTest {
            var thrown: Throwable? = null
            val failure = assertFailsWith<StrictSegmentsError> { strictSegments { thrown = readRacingAClose() } }
            assertTrue(thrown is ReleasedWhileInUse, "the close was refused where it happened: $thrown")
            assertEquals(1, failure.misuses.size, failure.message)
            // The refused close gave nothing back, so the value is still open: the report names it too.
            assertEquals(1, failure.leaked.size, failure.message)
        }
}
