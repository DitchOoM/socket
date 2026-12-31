@file:OptIn(
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.buffer.InternalBufferApi::class,
    com.ditchoom.outcome.InternalOutcomeApi::class,
)

package com.ditchoom.io.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.managed
import com.ditchoom.io.Deadline
import com.ditchoom.io.UnnamedFailure
import com.ditchoom.io.UnnamedFailures
import com.ditchoom.io.closeWriteFailed
import com.ditchoom.io.read
import com.ditchoom.io.readFailed
import com.ditchoom.io.transferFailed
import com.ditchoom.io.write
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.BusyKind
import com.ditchoom.outcome.CloseWriteFailed
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.HalfCloseNotOnTheWire
import com.ditchoom.outcome.LengthMismatch
import com.ditchoom.outcome.LossCause
import com.ditchoom.outcome.NotDecoded
import com.ditchoom.outcome.NotEncoded
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.PartAlreadyRead
import com.ditchoom.outcome.ReadAllFailed
import com.ditchoom.outcome.ReadAtLeastFailed
import com.ditchoom.outcome.ReadEachStopped
import com.ditchoom.outcome.ReadFailed
import com.ditchoom.outcome.SendFailed
import com.ditchoom.outcome.TooLarge
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.outcome.TrySendFailed
import com.ditchoom.outcome.WriteFailed
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.milliseconds

/**
 * What each stream call names as its failures, forced on the memory stream: the failure is the named one, and a `when` over the type
 * has no `else`, so a case added to a type is a compile error here until it is handled.
 */
class StreamFailureNamesTests {
    private fun hello(): ReadBuffer =
        BufferFactory.managed().allocate(5.bytes).apply {
            writeByte(1)
            resetForRead()
        }

    private val throwingEncoder =
        object : Encoder<Int> {
            override fun wireSize(
                value: Int,
                context: EncodeContext,
            ): WireSize = WireSize.exact(16.bytes)

            override fun encode(
                buffer: WriteBuffer,
                value: Int,
                context: EncodeContext,
            ): Unit = throw IllegalStateException("no")
        }

    private fun TransferFailed.transferName(): String =
        when (this) {
            is End -> "end"
            is DeadlinePassed -> "deadline"
        }

    private fun ReadAtLeastFailed.readName(): String =
        when (this) {
            is TransferFailed -> "transfer:" + transferName()
            is com.ditchoom.outcome.LimitExceeded -> "limit"
        }

    private fun SendFailed.sendName(): String =
        when (this) {
            is TransferFailed -> "transfer"
            is Busy -> "busy"
            is TooLarge -> "too large"
            is LengthMismatch -> "length"
        }

    private fun WriteFailed.writeName(): String =
        when (this) {
            is SendFailed -> "send:" + sendName()
            is NotEncoded -> "encoder"
        }

    private fun ReadEachStopped.stoppedName(): String =
        when (this) {
            is End -> "end"
            is NotDecoded -> "decoder"
        }

    private fun ReadFailed.framedName(): String =
        when (this) {
            is TransferFailed -> "transfer"
            is NotDecoded -> "decoder"
        }

    private fun CloseWriteFailed.closeName(): String =
        when (this) {
            is TransferFailed -> "transfer"
            HalfCloseNotOnTheWire -> "half close"
        }

    private fun ReadAllFailed.readAllName(): String =
        when (this) {
            is End -> "end"
            PartAlreadyRead -> "part"
        }

    private fun TrySendFailed.trySendName(): String =
        when (this) {
            is End -> "end"
            is Busy -> "busy"
            is TooLarge -> "too large"
        }

    @Test
    fun aReadAfterThePeerFinishedIsItsEnd() =
        runTest {
            val (left, right) = memoryStreamPair()
            left.closeWrite().fold({ }, { error("the finish ended with $it") })
            val why = right.read { }.bad()
            assertEquals("transfer:end", why.readName())
            assertEquals(End.PeerFinished, why)
        }

    @Test
    fun aReadAfterThePeerResetIsItsReset() =
        runTest {
            val (left, right) = memoryStreamPair()
            left.reset(MemoryStreamCode(7))
            assertIs<End.PeerReset>(right.read { }.bad())
        }

    @Test
    fun aReadThatWaitsPastItsDeadlineIsDeadlinePassed() =
        runTest {
            val (_, right) = memoryStreamPair()
            val why = right.read(Deadline.Within(10.milliseconds)) { }.bad()
            assertEquals("transfer:deadline", why.readName())
        }

    @Test
    fun aWriteAfterOurFinishIsAnEnd() =
        runTest {
            val (left, _) = memoryStreamPair()
            left.closeWrite().fold({ }, { error("the finish ended with $it") })
            val why = left.write(hello()).bad()
            assertIs<End>(why)
        }

    @Test
    fun aFinishAfterOurResetIsAnEnd() =
        runTest {
            val (left, _) = memoryStreamPair()
            left.reset(MemoryStreamCode(3))
            val why = left.closeWrite().bad()
            assertEquals("transfer", why.closeName())
            assertIs<End>(why)
        }

    @Test
    fun aThrowingEncoderIsNotEncodedAndTheStreamGoesOn() =
        runTest {
            val (left, right) = memoryStreamPair()
            val why = left.write(7, throwingEncoder).bad()
            assertIs<NotEncoded>(why)
            left.write(hello()).fold({ }, { error("the stream did not go on: $it") })
            left.closeWrite().fold({ }, { error("the finish ended with $it") })
            assertEquals(1, right.read { unguarded().remaining() }.fold({ it }, { error("read ended with $it") }))
        }

    @Test
    fun theNamedTypesAreTheOnesTheCasesBelongTo() {
        val end: End = End.PeerFinished
        val transfer: TransferFailed = end
        val read: ReadAtLeastFailed = transfer
        val write: WriteFailed = transfer
        val close: CloseWriteFailed = transfer
        val readAll: ReadAllFailed = end
        val trySend: TrySendFailed = end
        assertEquals(
            listOf("transfer:end", "send:transfer", "transfer", "end", "end"),
            listOf(read.readName(), write.writeName(), close.closeName(), readAll.readAllName(), trySend.trySendName()),
        )
        assertEquals("busy", Busy(BusyKind.Sender).trySendName())
        assertEquals("too large", TooLarge(2, 1).trySendName())
        assertEquals("busy", Busy(BusyKind.Sender).sendName())
        assertEquals("length", LengthMismatch(0, 5).sendName())
        assertEquals("send:length", LengthMismatch(0, 5).writeName())
        assertEquals("end", End.PeerFinished.stoppedName())
        assertEquals("decoder", NotDecoded(IllegalStateException()).stoppedName())
        assertEquals("half close", HalfCloseNotOnTheWire.closeName())
        assertEquals("part", PartAlreadyRead.readAllName())
        assertEquals("decoder", NotDecoded(IllegalStateException()).framedName())
    }

    /** An engine that answers a failure its verb does not name: the app is answered the end it came to, with that failure as its cause. */
    @Test
    fun anAnswerOfTheWrongKindIsTheLostEndWithTheFailureAsItsCauseAndATestFailsOnIt() {
        val before = UnnamedFailures.sink
        try {
            val told = mutableListOf<UnnamedFailure>()
            UnnamedFailures.sink = { told += it }
            val busy = Busy(BusyKind.Sender)
            val answered = transferFailed(busy)
            assertIs<End.Lost>(answered)
            assertEquals(busy, (answered.cause as LossCause.Failed).failure)
            assertEquals(busy.kind, answered.kind)
            assertIs<End.Lost>(readFailed(busy))
            assertIs<End.Lost>(closeWriteFailed(busy))
            assertEquals(listOf("transfer", "read", "closeWrite"), told.map { it.call })
            val ours = End.WeClosed(EndCode.None)
            assertSame(ours, transferFailed(ours))
            assertEquals(3, told.size)
            UnnamedFailures.failTests()
            val thrown = assertFailsWith<UnnamedFailure> { transferFailed(busy) }
            assertEquals(busy, thrown.failure)
        } finally {
            UnnamedFailures.sink = before
        }
    }

    private fun <R, F : com.ditchoom.outcome.Failure> Outcome<R, F>.bad(): F = fold({ error("it succeeded") }, { it })
}
