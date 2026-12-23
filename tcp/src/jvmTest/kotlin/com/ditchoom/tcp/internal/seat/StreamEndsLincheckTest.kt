package com.ditchoom.tcp.internal.seat

import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * [StreamEnds] model checked as a seat drives it: one writer, one reader and the peer on their own threads, over a socket that tells
 * its error once, to whichever call comes first. However they interleave, a read that met the end of a connection the peer reset is
 * told the reset, one that met the peer's FIN is told that, and a read that asked the write is always answered.
 *
 * The control [WritesUnmarked] MUST fail, or this check no longer reaches the write call that took the error and has not returned.
 */
abstract class StreamEndsModel {
    private val socket = AtomicInteger(UP)
    private val told = AtomicInteger(NOTHING)
    private val asked = AtomicInteger()
    private val ends = StreamEnds { known -> tell(known) }
    private val reset = TransportException(TransportFailure.Closed.ConnectionReset())
    private val brokenPipe = TransportException(TransportFailure.Closed.BrokenPipe())

    /** Whether the writer says that its call goes into the operating system. */
    internal abstract fun marksItsCalls(): Boolean

    private fun tell(end: StreamEnd.Known) = told.set(if (end is StreamEnd.Known.Lost) RESET else FINISHED)

    @Operation(nonParallelGroup = "peer")
    fun peerResets() = socket.compareAndSet(UP, RESET_UNTOLD).let { }

    @Operation(nonParallelGroup = "peer")
    fun peerFinishes() = socket.compareAndSet(UP, FIN).let { }

    @Operation(nonParallelGroup = "writer")
    fun write() {
        if (marksItsCalls()) ends.writeBegins()
        when {
            socket.compareAndSet(RESET_UNTOLD, RESET_TOLD) -> ends.writeFailed(reset)
            socket.get() == RESET_TOLD -> ends.writeFailed(brokenPipe)
            else -> ends.writeReturned()
        }
    }

    @Operation(nonParallelGroup = "reader")
    fun read() {
        if (told.get() != NOTHING || socket.get() == UP) return
        if (socket.compareAndSet(RESET_UNTOLD, RESET_TOLD)) return told.set(RESET)
        when (val end = ends.readMetTheEnd()) {
            is StreamEnd.Known -> tell(end)
            is StreamEnd.NotYet -> asked.set(1)
        }
    }

    @Validate
    fun theReadIsToldHowThePeerEnded() {
        val said = told.get()
        check(asked.get() == 0 || said != NOTHING) { "a read asked the write and was never answered" }
        if (said == NOTHING) return
        val expected = if (socket.get() == FIN) FINISHED else RESET
        check(said == expected) { "the read was told $said where the peer did $expected" }
    }

    private companion object {
        const val UP = 0
        const val RESET_UNTOLD = 1
        const val RESET_TOLD = 2
        const val FIN = 3

        const val NOTHING = 0
        const val RESET = 1
        const val FINISHED = 2
    }
}

class SeatsStreamEnds : StreamEndsModel() {
    override fun marksItsCalls() = true
}

class WritesUnmarked : StreamEndsModel() {
    override fun marksItsCalls() = false
}

private fun options(): ModelCheckingOptions =
    listOf(StreamEndsModel::peerResets, StreamEndsModel::peerFinishes).fold(
        ModelCheckingOptions().iterations(0).invocationsPerIteration(5000),
    ) { options, peer ->
        options.addCustomScenario {
            parallel {
                thread { actor(peer) }
                thread { repeat(3) { actor(StreamEndsModel::write) } }
                thread { repeat(3) { actor(StreamEndsModel::read) } }
            }
        }
    }

class StreamEndsLincheckTest {
    @Test
    fun aReadIsToldHowThePeerEndedHoweverItMeetsTheWrites() = options().check(SeatsStreamEnds::class.java)

    @Test
    fun aWriteThatDoesNotSayItIsInItsCallLetsAReadTakeAResetForTheEnd() {
        val failure = assertFailsWith<LincheckAssertionError> { options().check(WritesUnmarked::class.java) }
        assertContains(failure.message.orEmpty(), "the read was told 2 where the peer did 1")
    }
}
