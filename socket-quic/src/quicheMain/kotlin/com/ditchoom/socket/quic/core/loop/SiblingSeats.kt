package com.ditchoom.socket.quic.core.loop

import com.ditchoom.socket.quic.core.observe.LoopCounts
import com.ditchoom.socket.quic.core.observe.LoopOnly
import com.ditchoom.socket.quic.core.observe.TraceSection
import com.ditchoom.socket.quic.core.observe.traced
import com.ditchoom.socket.quic.core.time.LoopClock
import com.ditchoom.socket.quic.core.udp.DatagramBatchIo
import com.ditchoom.socket.quic.core.udp.ReceiveBatch
import com.ditchoom.socket.quic.core.udp.ReceiveBatchResult
import com.ditchoom.socket.quic.core.udp.Sibling
import com.ditchoom.socket.quic.core.udp.SiblingHome
import com.ditchoom.socket.quic.core.udp.Watch
import com.ditchoom.socket.quic.core.udp.watchSibling

/** A sibling in a poller slot of its own, read for [seats]: whether it may hold datagrams. Loop thread. */
@LoopOnly
internal class SiblingSeat(
    private val seats: SiblingSeats,
    val sibling: Sibling,
) {
    private var input = ReceiveInput.Maybe

    fun readable() {
        if (input != ReceiveInput.Backlog) input = ReceiveInput.Maybe
    }

    /** Reads what waits on it, as its input says it may, into its listener's route. */
    fun read(
        batch: ReceiveBatch,
        counts: LoopCounts,
        clock: LoopClock,
    ) {
        input = seats.read(sibling, input, batch, counts, clock)
    }

    /** A read threw: the sibling's alone, drained until the poller reports it again. */
    fun failed(counts: LoopCounts) {
        counts.receiveFailed()
        input = ReceiveInput.Drained
    }

    /** Off the poller: what reached it before it left is read once more, whatever the poller last said. */
    fun leaving() {
        input = ReceiveInput.Maybe
    }
}

/** Where a server's endpoint is, once its loop served it: the siblings' poller and slots are that loop's. */
internal sealed interface SiblingPlace {
    data object Unplaced : SiblingPlace

    class On(
        val loop: Loop,
    ) : SiblingPlace
}

/**
 * A server listener's [SiblingHome]: each sibling in a poller slot of its own on the listener's loop
 * ([LoopSlot.Member]), its datagrams read through [io] into [route] as arrived on the sibling's ticket. A sibling is
 * watched for reading only: a send it cannot take now waits on the listener's write interest, whose pass flushes every
 * socket's sends. Loop thread.
 */
@LoopOnly
internal class SiblingSeats(
    private val io: DatagramBatchIo,
    private val route: Route,
    private val readiness: Readiness,
) : SiblingHome {
    private var placement: SiblingPlace = SiblingPlace.Unplaced
    private val seated = ArrayList<Seated>()

    /** The serve phase on [loop]: the loop the listener stays on. */
    fun on(loop: Loop) {
        if (placement is SiblingPlace.Unplaced) placement = SiblingPlace.On(loop)
    }

    override fun watch(sibling: Sibling): Watch {
        val loop =
            when (val at = placement) {
                is SiblingPlace.On -> at.loop
                is SiblingPlace.Unplaced -> return Watch.NoLoop
            }
        val seat = SiblingSeat(this, sibling)
        val token = loop.seat(LoopSlot.Member(seat))
        val watch = loop.poller.watchSibling(sibling, token)
        when (watch) {
            is Watch.Watched -> {
                seated.add(Seated(seat, token))
                loop.readSibling(seat)
            }
            is Watch.Refused, is Watch.NoLoop -> loop.unseat(token)
        }
        return watch
    }

    override fun unwatch(sibling: Sibling) {
        val loop =
            when (val at = placement) {
                is SiblingPlace.On -> at.loop
                is SiblingPlace.Unplaced -> return
            }
        for (i in seated.indices) {
            val at = seated[i]
            if (at.seat.sibling !== sibling) continue
            seated.removeAt(i)
            loop.poller.remove(at.token)
            loop.unseat(at.token)
            at.seat.leaving()
            loop.readSibling(at.seat)
            return
        }
    }

    private class Seated(
        val seat: SiblingSeat,
        val token: Int,
    )

    /**
     * Reads what waits on [sibling], up to [MAX_PER_PASS] datagrams, handing each read to [route] as arrived on its
     * ticket; nothing when [input] says it is drained. How the read left it: a failed read leaves it drained.
     */
    fun read(
        sibling: Sibling,
        input: ReceiveInput,
        batch: ReceiveBatch,
        counts: LoopCounts,
        clock: LoopClock,
    ): ReceiveInput {
        if (input == ReceiveInput.Drained && readiness == Readiness.Polled) return input
        var left = input
        var taken = 0
        var cut = 0
        while (taken + cut + batch.limits.maxDatagrams <= MAX_PER_PASS) {
            val got = traced(TraceSection.ReceiveBatch) { io.receiveOn(sibling, batch) }
            cut += batch.takeTruncated()
            when (got) {
                is ReceiveBatchResult.Got, is ReceiveBatchResult.GotWithBacklog -> {
                    left = if (got is ReceiveBatchResult.GotWithBacklog) ReceiveInput.Backlog else ReceiveInput.Maybe
                    taken += batch.count
                    route.deliver(batch, clock.now(), sibling.ticket)
                }
                is ReceiveBatchResult.GotLast -> {
                    left = ReceiveInput.Drained
                    taken += batch.count
                    route.deliver(batch, clock.now(), sibling.ticket)
                    break
                }
                is ReceiveBatchResult.Nothing -> {
                    left = ReceiveInput.Drained
                    break
                }
                is ReceiveBatchResult.Failed -> {
                    taken += batch.count
                    route.deliver(batch, clock.now(), sibling.ticket)
                    counts.receiveFailed()
                    left = ReceiveInput.Drained
                    break
                }
            }
        }
        counts.received(taken)
        counts.truncated(cut)
        return left
    }
}
