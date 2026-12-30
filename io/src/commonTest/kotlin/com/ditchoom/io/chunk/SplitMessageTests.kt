@file:OptIn(com.ditchoom.io.InternalIoApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * A message whose buffers do not fit one gather, whose caller gives up or whose link is closed, wherever the gathers cut it: it goes whole,
 * or nothing of it goes and the link goes on, or the link ends. By hand: no thread, no time.
 */
class SplitMessageTests {
    /** How the caller hands over `abcdef`. */
    private enum class Shape {
        /** Three buffers, the first of which is the last of a full gather. */
        AcrossTwoGathers,

        /** One buffer in pieces of two, each in a gather of its own. */
        Staged,

        /** One buffer. */
        Lone,
    }

    /** A socket the test has take bytes, one gather at a time; it reads each write's memory only when it takes from it. */
    private class HeldSocket : GatherSink {
        lateinit var writer: PackingWriter
        val wire = StringBuilder()
        var ended = false
        private var inFlight = false

        override val cancelledCaller = CancelledCaller.WaitsForTheGather

        override fun gather(
            first: PendingWrite,
            count: Int,
        ) {
            if (ended) writer.gatherFailed(IllegalStateException("link ended")) else inFlight = true
        }

        override fun abandoned(expired: Boolean) = Unit

        override fun takenCancelled() {
            ended = true
        }

        fun takes(most: Int) {
            if (!inFlight) return
            inFlight = false
            var w: PendingWrite? = writer.stagedFirst
            var left = most
            repeat(writer.stagedCount) {
                val at = w!!
                val here = minOf(left, at.unsent)
                for (i in 0 until here) {
                    wire.append(
                        at.buffer[at.unsentFrom + i]
                            .toInt()
                            .toChar(),
                    )
                }
                left -= here
                w = at.nextInBatch
            }
            writer.gatherDone((most - left).toLong())
        }

        fun takesBytes(count: Int) = repeat(count) { takes(1) }

        fun takesAll() {
            while (inFlight) takes(Int.MAX_VALUE)
        }
    }

    private var socket = HeldSocket()
    private var writer = writerOf(socket)

    private fun writerOf(socket: HeldSocket) = PackingWriter(socket) { cont, result -> cont.resumeWith(result) }.also { socket.writer = it }

    private fun text(value: String): ReadBuffer =
        BufferFactory.managed().allocate(value.length.bytes).also { b ->
            value.forEach { b.writeByte(it.code.toByte()) }
            b.resetForRead()
        }

    private val pieces =
        object : StagedPieces {
            override fun takes(buffer: ReadBuffer) = true

            override val bytes = 2

            override fun put(
                source: ReadBuffer,
                from: Int,
                length: Int,
            ): ReadBuffer = BufferFactory.managed().allocate(length.bytes).also { it.set(0, source, from, length) }
        }

    /** Not a child of the test: a write that never ends is one a cancelled caller cannot leave, and the test must still end. */
    private fun CoroutineScope.started(write: suspend () -> Unit): Deferred<Throwable?> =
        CoroutineScope(coroutineContext.minusKey(Job)).async(start = CoroutineStart.UNDISPATCHED) {
            try {
                write()
                null
            } catch (e: Throwable) {
                e
            }
        }

    /** `abcdef` queued as [shape] says; the gather it starts in has nothing else left to go. */
    private fun CoroutineScope.message(
        shape: Shape,
        bound: Duration = Duration.INFINITE,
        asks: AsksWhatWent = AsksWhatWent.NoOne,
    ): Deferred<Throwable?> {
        if (shape != Shape.AcrossTwoGathers) {
            return started {
                withTimeout(bound) {
                    if (shape ==
                        Shape.Lone
                    ) {
                        writer.write(text("abcdef"), asks)
                    } else {
                        writer.writeStaged(listOf(text("abcdef")), pieces, asks)
                    }
                }
            }
        }
        started { writer.write(text("-")) }
        repeat(PackingWriter.MAX_BATCH - 1) { started { writer.write(text("-")) } }
        val message = started { withTimeout(bound) { writer.writeGroup(listOf(text("ab"), text("cd"), text("ef")), asks) } }
        socket.takes(1)
        socket.takes(PackingWriter.MAX_BATCH - 1)
        return message
    }

    private fun said() = socket.wire.toString().filter { it != '-' }

    @Test
    fun aCancelledMessageGoesWholeOrNotAtAllWhereverTheSocketStopped() =
        everyCut { shape, out ->
            val message = message(shape)
            socket.takesBytes(out)
            message.cancel()
            runCurrent()
            socket.takes(0)
            runCurrent()
            assertTrue(message.isCompleted, "$shape, $out out: the caller may leave once the socket's call is over")
            val next = started { writer.write(text("N")) }
            socket.takesAll()
            runCurrent()
            assertEquals(if (out == 0) "N" else "abcdefN", said(), "$shape, cancelled with $out bytes out")
            assertTrue(next.isCompleted)
            assertFalse(socket.ended)
        }

    @Test
    fun aPassedBoundEndsTheLinkOnlyWithAPartOut() =
        everyCut { shape, out ->
            val asks = WhatWent()
            val message = message(shape, 5.milliseconds, asks)
            socket.takesBytes(out)
            advanceTimeBy(6.milliseconds)
            runCurrent()
            socket.takes(0)
            runCurrent()
            assertEquals(if (out == 0) "Nothing" else "Part($out)", "${asks.went()}", "$shape, $out bytes out")
            assertEquals(out != 0, socket.ended, "$shape, $out bytes out")
            assertTrue(message.isCompleted)
            if (out == 0) {
                started { writer.write(text("N")) }
                socket.takesAll()
                assertEquals("N", said())
            }
        }

    @Test
    fun aCloseLetsTheMessageWithAPartOutGoToItsEnd() =
        everyCut { shape, out ->
            val message = message(shape)
            val behind = started { writer.writeGroup(listOf(text("x"), text("y"))) }
            socket.takesBytes(out)
            var gone = 0
            writer.finish(IllegalStateException("closed")) { gone++ }
            runCurrent()
            assertTrue(behind.isCompleted, "a write that waits behind fails at once")
            val late = started { writer.write(text("z")) }
            assertTrue(late.isCompleted)
            socket.takes(0)
            socket.takesAll()
            runCurrent()
            assertEquals(1, gone, "$shape, $out bytes out: the close is told once")
            assertEquals(if (out == 0) "" else "abcdef", said(), "$shape, $out bytes out")
            assertEquals(out == 0, message.await() is IllegalStateException, "the writer hears how its message went")
        }

    @Test
    fun aCloseOfAFreeLinkIsToldAtOnce() =
        runTest {
            var gone = 0
            started { writer.write(text("a")) }
            socket.takesAll()
            writer.finish(IllegalStateException("closed")) { gone++ }
            writer.finish(IllegalStateException("closed twice")) { gone++ }
            assertEquals(2, gone)
        }

    /** The peer reads the copy of a cancelled message's rest, which goes back to its factory once it is out. */
    @Test
    fun theCopiesOfACancelledMessageAreGivenBack() =
        runTest {
            var out = 0
            val counting =
                object : BufferFactory by BufferFactory.managed() {
                    override fun allocate(
                        size: ByteCount,
                        byteOrder: ByteOrder,
                    ): PlatformBuffer {
                        out++
                        val made = BufferFactory.managed().allocate(size, byteOrder)
                        return object : PlatformBuffer by made {
                            override fun freeNativeMemory() {
                                out--
                            }
                        }
                    }
                }
            val sink = HeldSocket()
            val copying =
                object : GatherSink by sink {
                    override val copies = counting
                }
            val held = PackingWriter(copying) { cont, result -> cont.resumeWith(result) }.also { sink.writer = it }
            val message = async(start = CoroutineStart.UNDISPATCHED) { held.writeGroup(listOf(text("ab"), text("cd"))) }
            sink.takes(1)
            message.cancel()
            runCurrent()
            sink.takes(0)
            assertEquals(2, out)
            sink.takesAll()
            assertEquals("abcd", sink.wire.toString())
            assertEquals(0, out, "copies still held after the message is out")
        }

    /** A gather that copies does so some time after its write was taken: until then the caller's memory is read, and the caller may not leave. */
    @Test
    fun aCallerOfACopyingLinkLeavesOnceTheCopyIsMade() =
        runTest {
            for (buffers in 1..2) {
                val sink =
                    object : GatherSink {
                        override fun gather(
                            first: PendingWrite,
                            count: Int,
                        ) = Unit

                        override fun takenCancelled() = Unit
                    }
                val copying = PackingWriter(sink) { cont, result -> cont.resumeWith(result) }
                val message = async(start = CoroutineStart.UNDISPATCHED) { copying.writeGroup(List(buffers) { text("ab") }) }
                message.cancel()
                runCurrent()
                assertFalse(message.isCompleted, "$buffers buffers: the caller left while its memory is read")
                copying.gatherCopied()
                runCurrent()
                assertTrue(message.isCompleted, "$buffers buffers: the caller waits although the copy is made")
            }
        }

    /** One test for them all: what [runTest] answers must be returned, or JS and Wasm run its body after the test. */
    private fun everyCut(case: suspend TestScope.(Shape, Int) -> Unit): TestResult =
        runTest {
            for (shape in Shape.entries) {
                for (out in 0..5) {
                    socket = HeldSocket()
                    writer = writerOf(socket)
                    case(shape, out)
                }
            }
        }
}
