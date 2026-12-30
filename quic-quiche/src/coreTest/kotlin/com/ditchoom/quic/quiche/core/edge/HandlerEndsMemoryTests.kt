@file:OptIn(ExperimentalAtomicApi::class, InternalBufferApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.sched.SendRule
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.read
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.Shutdown
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/** A stream that is over gives its send queue's memory back, once, however the handler that wrote to it ended, under both send rules. */
class HandlerEndsMemoryTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aHandlerThatReturnedGivesItsChunkBack() = gaveBack(client = {}) { }

    @Test
    fun aHandlerThatThrewGivesItsChunkBack() = gaveBack(client = {}) { throw OfTheHandler() }

    @Test
    fun aHandlerThatThrewACancellationGivesItsChunkBack() = gaveBack(client = {}) { throw CancellationException("the handler's own") }

    @Test
    fun aHandlerThatWasCancelledGivesItsChunkBack() =
        gaveBack(client = {}) {
            currentCoroutineContext().cancel()
            awaitCancellation()
        }

    @Test
    fun aHandlerThatResetItsStreamGivesItsChunkBack() = gaveBack(client = {}) { it.abandon(QuicAppErrorCode(7L)) }

    @Test
    fun aHandlerWhosePeerStoppedTheStreamGivesItsChunkBack() =
        gaveBack(client = { it.receive.stop(QuicAppErrorCode(7L)) }) { awaitCancellation() }

    @Test
    fun aHandlerThatThrewAsItsPeerStoppedTheStreamGivesItsChunkBack() {
        val stopping = CompletableDeferred<Unit>()
        gaveBack(client = {
            stopping.complete(Unit)
            it.receive.stop(QuicAppErrorCode(7L))
        }) {
            stopping.await()
            throw OfTheHandler()
        }
    }

    @Test
    fun aHandlerWhoseConnectionEndedGivesItsChunkBack() = gaveBack(client = {}) { awaitCancellation() }

    /** The same for what a receive-only stream holds for its reader. */
    @Test
    fun aHandlerThatThrewWithBytesUnreadGivesThemBack() =
        recordedBlocking {
            for (rule in listOf(SendRule.ByLoop, SendRule.InPlace)) {
                val memory = EachOnce()
                val threw = CompletableDeferred<Unit>()
                withCoreServer(realClock, sends = rule, factory = memory, onConnection = { core ->
                    core.public().acceptEachStream {
                        val stream = assertIs<CoreReceiveStream>(this)
                        stream.seam.read { it.readByte() }.getOrElse { throw AssertionError("nothing to read: $it") }
                        threw.complete(Unit)
                        throw OfTheHandler()
                    }
                }) { server ->
                    val connection = connectCore(realClock, server.port, loops = loops).connection.public()
                    val stream = connection.openUni().getOrElse { throw AssertionError("no stream: $it") }
                    assertIs<StreamWrite.Written>(stream.seam.writeAndFree(payload()))
                    withTimeout(10.seconds) { threw.await() }
                    connection.close(Shutdown.Graceful())
                }
                memory.assertAllBack(rule)
            }
        }

    private class OfTheHandler : IllegalStateException("the handler's own")

    /**
     * A handler writes, and once the client read that, ends by [ends] while the client does [client]; then the connection is closed. Every
     * buffer the server took is back, each once.
     */
    private fun gaveBack(
        client: suspend (QuicStream) -> Unit,
        ends: suspend (CoreBidiStream) -> Unit,
    ) = recordedBlocking {
        for (rule in listOf(SendRule.ByLoop, SendRule.InPlace)) {
            val memory = EachOnce()
            val read = CompletableDeferred<Unit>()
            withCoreServer(realClock, sends = rule, factory = memory, onConnection = { core ->
                core.public().acceptEachStream {
                    val stream = assertIs<CoreBidiStream>(this)
                    assertIs<StreamWrite.Written>(stream.send.seam.writeAndFree(payload()))
                    read.await()
                    ends(stream)
                }
            }) { server ->
                val connection = connectCore(realClock, server.port, loops = loops).connection.public()
                val stream = connection.open().getOrElse { throw AssertionError("no stream: $it") }
                assertIs<StreamWrite.Written>(stream.send.seam.writeAndFree(payload()))
                stream.receive.seam
                    .read { it.remaining() }
                    .getOrElse { throw AssertionError("nothing to read: $it") }
                read.complete(Unit)
                val doing = launch { client(stream) }
                withTimeout(10.seconds) { doing.join() }
                connection.close(Shutdown.Graceful())
            }
            memory.assertAllBack(rule)
        }
    }

    private suspend fun EachOnce.assertAllBack(rule: SendRule) {
        eventually { out() == 0 }
        assertEquals(0, out(), "$rule: buffers the server took and never gave back")
        assertEquals(0, givenTwice(), "$rule: buffers given back more than once")
    }

    private fun payload() =
        BufferPool.io.allocate(PAYLOAD.bytes).apply {
            repeat(PAYLOAD) { writeByte(it.toByte()) }
            resetForRead()
        }

    private companion object {
        const val PAYLOAD = 600
    }
}

/** Lends pool memory and counts, by buffer, how often each came back. */
internal class EachOnce : BufferFactory by BufferPool.io {
    private val out = AtomicInt(0)
    private val twice = AtomicInt(0)

    fun out(): Int = out.load()

    fun givenTwice(): Int = twice.load()

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer {
        out.incrementAndFetch()
        return Lent(BufferPool.io.allocate(size, byteOrder))
    }

    private inner class Lent(
        private val real: PlatformBuffer,
    ) : PlatformBuffer by real,
        BufferWrapper {
        private val frees = AtomicInt(0)

        override fun wrapped(): PlatformBuffer = real

        override fun freeNativeMemory() {
            if (frees.incrementAndFetch() > 1) {
                twice.incrementAndFetch()
                return
            }
            out.fetchAndAdd(-1)
            real.freeNativeMemory()
        }
    }
}
