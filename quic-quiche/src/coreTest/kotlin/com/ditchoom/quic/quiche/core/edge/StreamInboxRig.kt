package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.loop.Pushed
import com.ditchoom.io.loop.Shut
import com.ditchoom.io.loop.WorkInbox
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.AbortWhy
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.HandedOnceWork
import com.ditchoom.quic.quiche.core.conn.HeldEnd
import com.ditchoom.quic.quiche.core.conn.HeldOver
import com.ditchoom.quic.quiche.core.conn.HeldStream
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.conn.RestedRun
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.stream.HeldFor
import com.ditchoom.quic.quiche.core.stream.SendBook
import com.ditchoom.quic.quiche.core.stream.StreamTable
import com.ditchoom.quic.quiche.core.testing.HandClock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlin.coroutines.CoroutineContext

/** A connection whose loop is a real work inbox the test drains. */
internal class LoopInboxHost(
    override val bufferFactory: BufferFactory = leakedMemory(),
) : OutboxHost,
    InboxHost {
    override val sentInline = InlineRun()
    override val clocks: com.ditchoom.io.Clocks = HandClock().clocks()
    override var decodePolicy: com.ditchoom.io.decode.DecodePolicy = com.ditchoom.io.decode.DecodePolicy.Measured
    override val decodePlacement: com.ditchoom.io.decode.DecodeDemotions =
        com.ditchoom.io.decode
            .DecodeDemotions()

    /** What the connection keeps for its next read, until it ends. */
    val idle = IdleRead()

    override fun lentBytes() = LentBytes(idle, bufferFactory)

    override fun overranOnLoop(): String = "test"

    override fun overranSession(): String = "test"

    override val counts: com.ditchoom.quic.quiche.core.observe.ConnCounts =
        com.ditchoom.quic.quiche.core.observe
            .ConnCounts()

    val loop = WorkInbox<ConnWork, ConnEnd>()
    val handed = ArrayList<ConnWork>()

    override val book = SendBook()

    override fun closePoint(): ClosePoint = ClosePoint.Before

    override fun end(): EdgeEnd = EdgeEnd.Open

    override fun handToLoop(work: ConnWork) {
        handed += work
        when (val pushed = loop.push(work)) {
            is Shut -> work.gone(pushed.end)
            is Pushed.Open -> Unit
        }
    }

    override fun stopReading(
        stream: QuicStreamId,
        code: QuicAppErrorCode,
        why: AbortWhy,
    ) = handToLoop(Stops(stream, code, why))

    class Stops(
        private val stream: QuicStreamId,
        private val code: QuicAppErrorCode,
        private val why: AbortWhy,
    ) : ConnWork() {
        override fun run(inside: Inside) = on(inside.streams)

        fun on(table: StreamTable) = table.stopReading(stream, code, why)

        override fun gone(end: ConnEnd) = Unit
    }

    /** The loop's part of our reset of a stream's sending side. */
    class Resets(
        private val stream: QuicStreamId,
        private val code: QuicAppErrorCode,
    ) : ConnWork() {
        override fun run(inside: Inside) = on(inside.streams)

        fun on(table: StreamTable) = table.resetSend(stream, code, AbortWhy.AppAsked)

        override fun gone(end: ConnEnd) = Unit
    }

    /** The loop's turn: the inbox's work runs. */
    fun runQueued(table: StreamTable) {
        loop.drain {
            if (it is HandedOnceWork) it.begins()
            it.runsOn(table)
        }
    }

    var left = 0

    override fun receiverLeft(stream: QuicStreamId) {
        left++
    }

    /** What the connection's end holds of the one stream a test ends. */
    var held = HeldStream(RestedRun(), HeldEnd.Open, bufferFactory, HeldFor.Receiver)

    override fun behind(
        stream: QuicStreamId,
        kept: RestedRun,
    ) = held.behind(kept)

    override fun over(stream: QuicStreamId): HeldOver = held.over()
}

/** Work of an inbox's, or of the host's stop, run as the loop runs it; anything else is not this test's. */
internal fun ConnWork.runsOn(table: StreamTable) =
    when (this) {
        is StreamInbox.Again -> on(table)
        is StreamInbox.Leaves -> on(table)
        is StreamInbox.Stopped -> on(table)
        is LoopInboxHost.Stops -> on(table)
        is LoopInboxHost.Resets -> on(table)
        else -> Unit
    }

/** A handler lane whose calls the test runs, one at a time. */
internal class PlayedLane : CoroutineDispatcher() {
    private val steps = ArrayDeque<Runnable>()

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) = steps.addLast(block)

    fun hasCalls(): Boolean = steps.isNotEmpty()

    fun runNext() = steps.removeFirst().run()

    fun runRest() {
        while (steps.isNotEmpty()) steps.removeFirst().run()
    }
}
