package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.outcome.End
import com.ditchoom.quic.AbortWhy
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicStreamReceiver
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.StreamRecvStep
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.observe.testDriverActions
import com.ditchoom.quic.quiche.core.stream.Awaits
import com.ditchoom.quic.quiche.core.stream.EarlyCopy
import com.ditchoom.quic.quiche.core.stream.SendBook
import com.ditchoom.quic.quiche.core.stream.Side
import com.ditchoom.quic.quiche.core.stream.StreamIo
import com.ditchoom.quic.quiche.core.stream.StreamTable
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import com.ditchoom.quic.quiche.core.testing.HandClock
import com.ditchoom.quic.quiche.core.testing.testLoopMemory
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A stream with a receiver ends: the peer's bytes and its FIN or reset arrive, our side finishes, the app may stop reading, a full send queue may
 * get room, the loop takes its queued work and the lane makes its calls. Every order of these is played on the loop's real pieces, for each kind
 * of receiver; when nothing is left to do the stream has no entry, and the receiver's seat was given back once.
 */
class StreamEndsOrdersTests {
    /** What may happen; the moves of one enum constant are alike, and those of [PeersBytes] come before [PeersEnd]. */
    private enum class Move { PeersBytes, PeersEnd, Loop, Lane, OurEnd, Extra }

    private enum class PeersEnd { Fin, Reset }

    private enum class Extra { None, AppStops, RoomForReplies }

    private enum class Takes { All, Nothing, Throws }

    private class Receives(
        private val takes: Takes,
    ) : QuicStreamReceiver {
        var ends = 0

        override fun onBytes(bytes: ReadBuffer) =
            when (takes) {
                Takes.All -> bytes.position(bytes.limit())
                Takes.Nothing -> Unit
                Takes.Throws -> throw PlantedInReceiver()
            }

        override fun onEnd(end: End) {
            ends++
        }
    }

    private class PlantedInReceiver : RuntimeException("planted in onBytes")

    /** One stream, its receiver, and quiche's part of it. */
    private class Rig(
        private val peersEnd: PeersEnd,
        private val extra: Extra,
        private val takes: Takes,
    ) {
        private val api = StubQuicheApi()
        private val q = QuicheConnRef(api, QuicheConn(1L))
        private val table = StreamTable(q, StreamIo(q, testDriverActions()), QuicRole.Client, drains, EarlyCopy.Off, SendBook())
        private val stream = QuicStreamId(0L)
        private val host = LoopInboxHost()
        private val lane = PlayedLane()
        private val receiver = Receives(takes)
        private val replies = StreamOutbox(host, stream, SenderGate(HandClock().clocks()))
        private val inbox = StreamInbox(host, stream, lane, receiver, QuicAppErrorCode(1L), replies)

        init {
            if (extra == Extra.RoomForReplies) {
                replies.queue(BufferFactory.deterministic().allocate(OUTBOX_CAPACITY.bytes), 0, WriteEnd.More)
            }
            replies.listen(inbox)
            table.entry(stream).park(inbox, Awaits.Reply)
        }

        fun play(move: Move) =
            when (move) {
                Move.PeersBytes -> arrives(StreamRecvStep.data(3, fin = false))
                Move.PeersEnd ->
                    arrives(
                        when (peersEnd) {
                            PeersEnd.Fin -> StreamRecvStep.data(0, fin = true)
                            PeersEnd.Reset -> StreamRecvStep.reset(QuicAppErrorCode(9L))
                        },
                    )
                Move.Loop -> host.runQueued(table)
                Move.Lane -> laneRuns()
                Move.OurEnd -> table.sendEnded(stream, Side.Finished)
                Move.Extra ->
                    when (extra) {
                        Extra.None -> Unit
                        Extra.AppStops -> {
                            // As the public stream's stop does it.
                            host.stopReading(stream, QuicAppErrorCode(2L), AbortWhy.AppAsked)
                            inbox.stopped()
                        }
                        Extra.RoomForReplies -> quicheTakesTheReplies()
                    }
            }

        private fun arrives(step: StreamRecvStep) {
            api.streamRecvSteps.addLast(step)
            pass()
        }

        /** The loop looks at what quiche says is readable. */
        private fun pass() {
            api.readableStreams.clear()
            if (api.streamRecvSteps.isNotEmpty()) api.readableStreams.addLast(stream.id)
            table.wake()
        }

        private fun laneRuns() {
            try {
                if (lane.hasCalls()) lane.runNext()
            } catch (_: PlantedInReceiver) {
                // The lane's own handler has it.
            }
        }

        private fun quicheTakesTheReplies() {
            replies.loopEnters()
            while (replies.headPiece() > 0) replies.handed(replies.headPiece())
            replies.loopLeaves()
        }

        /** Runs all that is left, and tells what is wrong then. */
        fun settled(): String {
            repeat(ROUNDS) {
                pass()
                host.runQueued(table)
                laneRuns()
            }
            val wrong =
                listOfNotNull(
                    "${table.liveStreams()} entries".takeIf { table.liveStreams() != 0 },
                    "the seat given back ${host.left} times".takeIf { host.left != 1 },
                    "the end told ${receiver.ends} times".takeIf { extra != Extra.AppStops && takes != Takes.Throws && receiver.ends != 1 },
                )
            replies.letGo()
            host.idle.close()
            return wrong.joinToString()
        }
    }

    private class Orders(
        private val peersEnd: PeersEnd,
        private val extra: Extra,
        private val takes: Takes,
    ) {
        var played = 0
        val wrong = ArrayList<String>()

        fun walk(
            before: List<Move>,
            left: Map<Move, Int>,
        ) {
            if (left.isEmpty()) return play(before)
            for (move in left.keys) {
                if (move == Move.PeersEnd && Move.PeersBytes in left) continue
                val rest = if (left.getValue(move) == 1) left - move else left + (move to left.getValue(move) - 1)
                walk(before + move, rest)
            }
        }

        private fun play(order: List<Move>) {
            played++
            val rig = Rig(peersEnd, extra, takes)
            order.forEach(rig::play)
            val why = rig.settled()
            if (why.isNotEmpty()) wrong += "$takes, $peersEnd, $extra: ${order.joinToString(" ")}: $why"
        }
    }

    private fun every(
        extra: Extra,
        orders: Int,
    ) {
        val moves = mapOf(Move.PeersBytes to 1, Move.PeersEnd to 1, Move.Loop to 2, Move.Lane to 2, Move.OurEnd to 1)
        val all = if (extra == Extra.None) moves else moves + (Move.Extra to 1)
        for (takes in Takes.entries) {
            for (end in PeersEnd.entries) {
                val walk = Orders(end, extra, takes)
                walk.walk(emptyList(), all)
                assertEquals(orders, walk.played)
                assertEquals(emptyList(), walk.wrong.take(SHOWN), "${walk.wrong.size} of $orders orders")
            }
        }
    }

    @Test
    fun aStreamThatEndedBothWaysLeavesTheTableInEveryOrder() = every(Extra.None, orders = 630)

    @Test
    fun aStreamItsAppStoppedLeavesTheTableInEveryOrder() = every(Extra.AppStops, orders = 5_040)

    @Test
    fun aStreamWhoseReplyWaitedForRoomLeavesTheTableInEveryOrder() = every(Extra.RoomForReplies, orders = 5_040)

    private companion object {
        /** The memory the loops share: one for all orders. */
        val drains = testLoopMemory().drains

        /** More than any order leaves to do. */
        const val ROUNDS = 6
        const val SHOWN = 5
    }
}
