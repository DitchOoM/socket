@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.io.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LinkReads
import com.ditchoom.io.message.readAll
import com.ditchoom.io.message.receive
import com.ditchoom.io.message.send
import com.ditchoom.io.read
import com.ditchoom.io.testkit.message.MemoryKind
import com.ditchoom.io.testkit.message.memoryLossyPair
import com.ditchoom.io.testkit.message.memoryMessagePair
import com.ditchoom.io.testkit.wait.handClock
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What arrives at an in-memory link, stream or channel as its reader is cancelled is there for the next read, as on the real ones. The test's
 * dispatcher runs nothing until it is told, so the cancel comes after the arrival woke the reader and before the reader ran.
 */
@OptIn(ExperimentalCoroutinesApi::class, InternalIoApi::class)
class CancelledWaitKeepsWhatCameTests {
    private suspend fun TestScope.nextHasIt(
        arrives: suspend () -> Unit,
        read: suspend () -> String,
    ) {
        val first = async { read() }
        runCurrent()
        arrives()
        first.cancel()
        runCurrent()
        val second = async { read() }
        runCurrent()
        check(second.isCompleted) { "what came was lost with the read that was cancelled" }
        assertEquals("kept", second.await())
    }

    @Test
    fun aByteLink() =
        runTest {
            val link = MemoryByteLink()
            nextHasIt({ link.peerSends("kept") }) { link.readOnce() }
        }

    @Test
    fun aByteStream() =
        runTest {
            val stream = MemoryByteIn()
            nextHasIt({ stream.sends("kept") }) { stream.read { readString() }.fold({ it }, { "$it" }) }
        }

    @Test
    fun aStream() =
        runTest {
            val (left, right) = memoryStreamPair()
            nextHasIt({ left.write(bufferOf("kept")) }) { right.read { readString() }.fold({ it }, { "$it" }) }
        }

    @Test
    fun anAcceptedStream() =
        runTest {
            val connection = MemoryConnection()
            connection.completeHandshake()
            var accepted = 0

            suspend fun acceptOne() = connection.remote.acceptEach { accepted++ }

            val first = async { acceptOne() }
            runCurrent()
            connection.local.open()
            first.cancel()
            runCurrent()
            val second = async { acceptOne() }
            runCurrent()
            assertEquals(1, accepted, "the stream was lost with the accept that was cancelled")
            second.cancel()
        }

    @Test
    fun aMessage() =
        runTest {
            val (left, right) = memoryMessagePair(clock = handClock())
            nextHasIt({
                left.send(MemoryKind.Text, bufferOf("kept"))
            }) { right.receive { readAll() }.fold({ it.fold({ all -> all.readText(4) }, { why -> "$why" }) }, { "$it" }) }
        }

    @Test
    fun aLossyMessage() =
        runTest {
            val (left, right) = memoryLossyPair()
            nextHasIt({ left.send(bufferOf("kept")) }) {
                var got = "closed"
                right.receive { got = it.payload.readString() }
                got
            }
        }

    private suspend fun MemoryByteLink.readOnce(): String {
        val into = BufferFactory.Default.allocate(16.bytes)
        var got = "nothing"
        read(
            into,
            object : LinkReads {
                override fun bytes(count: Int) {
                    into.resetForRead()
                    got = into.readText(count)
                }

                override fun finished() = Unit

                override fun ended(end: End) = Unit
            },
        )
        return got
    }

    private fun bufferOf(text: String): ReadBuffer =
        BufferFactory.Default.allocate(text.length.bytes).also {
            it.writeText(text)
            it.resetForRead()
        }
}
