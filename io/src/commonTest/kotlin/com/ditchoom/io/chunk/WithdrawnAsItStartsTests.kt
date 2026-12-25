@file:OptIn(InternalIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.InternalIoApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A message whose caller gives up as it takes a free link: it is withdrawn before the gather it would have started is made, so there is no
 * gather. The caller hears its own cancel, and the link is the next writer's: a write, the end and a close all go on. The order is the
 * test's: the caller is cancelled from inside its own call, or before it.
 */
class WithdrawnAsItStartsTests {
    /** Takes every gather whole, at once. */
    private class Socket(
        override val cancelledCaller: CancelledCaller,
    ) : GatherSink {
        lateinit var writer: PackingWriter
        val wire = StringBuilder()

        override fun gather(
            first: PendingWrite,
            count: Int,
        ) {
            var from = first
            var n = count
            while (true) {
                var taken = 0L
                var w = from
                for (i in 0 until n) {
                    val b = w.buffer
                    for (at in 0 until w.unsent) wire.append(b.get(w.unsentFrom + at).toInt().toChar())
                    taken += w.unsent
                    if (i + 1 < n) w = w.nextInBatch!!
                }
                writer.gatherCopied()
                if (!writer.advance(taken)) return
                from = writer.stagedFirst
                n = writer.stagedCount
            }
        }

        override fun takenCancelled() = error("nothing of the message was out")
    }

    /** Runs [asItStarts] as a message is about to ask for the link, its caller already waiting. */
    private class AsItStarts : WriteTally by WriteTally.Off {
        var run: () -> Unit = { }

        override fun writeCall(buffers: Int) = run()
    }

    private object ThreeBytesAtATime : StagedPieces {
        override fun takes(buffer: ReadBuffer) = true

        override val bytes = 3

        override fun put(
            source: ReadBuffer,
            from: Int,
            length: Int,
        ): ReadBuffer = BufferFactory.managed().allocate(length.bytes).also { it.set(0, source, from, length) }
    }

    private fun text(s: String): ReadBuffer =
        BufferFactory.managed().allocate(s.length.bytes).also { b ->
            s.forEach { b.writeByte(it.code.toByte()) }
            b.resetForRead()
        }

    private val messages: Map<String, suspend PackingWriter.() -> Int> =
        mapOf(
            "a gather" to { writeGroup(listOf(text("head"), text("body"))) },
            "more buffers than a gather takes" to { writeGroup(List(PackingWriter.MAX_BATCH + 1) { text("x") }) },
            "a message copied a piece at a time" to { writeStaged(listOf(text("headbody")), ThreeBytesAtATime) },
        )

    private suspend fun told(call: suspend () -> Unit): String =
        try {
            call()
            "over"
        } catch (_: CancellationException) {
            "cancelled"
        } catch (e: Throwable) {
            "${e::class.simpleName}"
        }

    /** [doomed] withdrawn on a free link, then what everybody after it hears. */
    private fun TestScope.after(
        sink: Socket,
        doomed: suspend PackingWriter.() -> Unit,
    ): List<String> {
        val heard = mutableListOf<String>()
        val tally = AsItStarts()
        val writer = PackingWriter(sink, tally) { cont, result -> cont.resumeWith(result) }.also { sink.writer = it }
        val caller = CoroutineScope(Job())
        caller.launch(start = CoroutineStart.UNDISPATCHED) {
            tally.run = { caller.cancel() }
            heard += "message " + told { writer.doomed() }
        }
        tally.run = { }

        fun next(
            name: String,
            call: suspend () -> Unit,
        ) {
            var said = "waits for ever"
            val waiting = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { said = told(call) }
            runCurrent()
            heard += "$name $said"
            waiting.cancel()
        }
        next("write") { writer.write(text("ab")) }
        next("group") { writer.writeGroup(listOf(text("c"), text("d"))) }
        next("end") { writer.endAfterWrites(IllegalStateException("ended")) }
        return heard
    }

    private val goesOn = listOf("message cancelled", "write over", "group over", "end over")

    @Test
    fun aMessageCancelledAsItTakesTheLinkLeavesTheLinkFree() =
        runTest {
            for (callers in CancelledCaller.entries) {
                for ((name, message) in messages) {
                    val sink = Socket(callers)
                    assertEquals(goesOn, after(sink) { message() }, "$name, a caller that $callers")
                    assertEquals("abcd", sink.wire.toString(), "$name, a caller that $callers")
                }
            }
        }

    @Test
    fun aMessageOfACallerCancelledBeforeItLeavesTheLinkFree() =
        runTest {
            for (callers in CancelledCaller.entries) {
                for ((name, message) in messages) {
                    val sink = Socket(callers)
                    val heard =
                        after(sink) {
                            currentCoroutineContext().cancel()
                            message()
                        }
                    assertEquals(goesOn, heard, "$name, a caller that $callers")
                    assertEquals("abcd", sink.wire.toString(), "$name, a caller that $callers")
                }
            }
        }

    @Test
    fun aCloseAfterItIsToldThatNothingIsLeft() =
        runTest {
            for ((name, message) in messages) {
                val sink = Socket(CancelledCaller.WaitsForTheGather)
                val tally = AsItStarts()
                val writer = PackingWriter(sink, tally) { cont, result -> cont.resumeWith(result) }.also { sink.writer = it }
                val caller = CoroutineScope(Job())
                tally.run = { caller.cancel() }
                caller.launch(start = CoroutineStart.UNDISPATCHED) { told { writer.message() } }
                var gone = 0
                writer.finish(IllegalStateException("closed")) { gone++ }
                assertEquals(1, gone, name)
            }
        }
}
