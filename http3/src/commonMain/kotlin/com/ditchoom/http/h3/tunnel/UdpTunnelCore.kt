@file:OptIn(ExperimentalAtomicApi::class, InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.http.h3.tunnel

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.http.h3.AfterGivingUp
import com.ditchoom.http.h3.CapsuleStreamReader
import com.ditchoom.http.h3.CapsuleTaken
import com.ditchoom.http.h3.CapsuleTurn
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.HttpDatagramRoute
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.http.h3.VarIntCodec
import com.ditchoom.http.h3.tooManyGivenUp
import com.ditchoom.http.h3.webtransport.DatagramHandoff
import com.ditchoom.http.h3.webtransport.LinkDatagrams
import com.ditchoom.http.h3.webtransport.RawStream
import com.ditchoom.http.h3.webtransport.RingTally
import com.ditchoom.http.h3.webtransport.SessionPrefixed
import com.ditchoom.http.h3.webtransport.connectionError
import com.ditchoom.http.h3.webtransport.sendDatagram
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.datagram.DatagramDrop
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.outcome.End
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicSendSeam
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What became of a datagram that came out of the tunnel. */
internal sealed interface DatagramTaken {
    /** Its Context ID has no meaning here: dropped (RFC 9298 section 5). */
    data object UnknownContext : DatagramTaken

    /** It broke [rule]: the tunnel is over. */
    class Broken(
        val rule: Http3Violation,
    ) : DatagramTaken
}

/** What became of a payload that came out of the tunnel. */
internal enum class PayloadTaken : DatagramTaken {
    Taken,
    Dropped,

    /** Taken or dropped, and counted in the form's tally before its reader could have it. */
    Counted,

    /** Dropped, and no later one will be taken: the target cannot be reached any more, so the tunnel is over. */
    TargetGone,
}

/** Where the UDP payloads that come out of a tunnel go. Called by one caller at a time; it must not suspend, block, or keep the bytes. */
internal interface PayloadSink {
    /** Of the tunnel this is the end of. */
    val tally: UdpTunnelTally

    fun take(payload: ReadBuffer): PayloadTaken

    /** Nothing more comes. */
    fun over()
}

/** What the HTTP datagrams and the capsules of a tunnel mean, and what this end says on its request stream meanwhile. */
internal interface TunnelForm {
    /** Of the tunnel this is the form of. */
    val tally: UdpTunnelTally

    /** The octets in front of a UDP payload, behind the stream's own id. */
    val ahead: ByteCount

    /** One HTTP datagram, from its Context ID on. Called by one caller at a time; it must not suspend, block, or keep the bytes. */
    fun take(datagram: ReadBuffer): DatagramTaken

    /** What becomes of the capsule of [type], [length] octets long, which is no DATAGRAM. */
    fun begins(
        type: Long,
        length: Long,
    ): CapsuleTurn<TunnelOver>

    /** A capsule that [begins] holds is whole: [capsule] is all of it, its type first. */
    fun held(capsule: ReadBuffer): CapsuleTaken<TunnelOver>

    /** Writes what this end has to say on the request stream, as long as the tunnel is open; answers only when that cannot go on. */
    suspend fun speak(stream: QuicSendSeam): TunnelOver

    /** Nothing more comes. */
    fun over()
}

/** A tunnel to one target (RFC 9298 section 5): Context ID 0 alone, whose payloads go [into] the sink. Nothing is said on its stream. */
internal class ToOneTarget(
    private val into: PayloadSink,
) : TunnelForm {
    override val tally: UdpTunnelTally get() = into.tally
    override val ahead: ByteCount get() = UDP_CONTEXT_BYTES.bytes

    override fun take(datagram: ReadBuffer): DatagramTaken =
        when (readContext(datagram)) {
            TunnelDatagram.Payload -> into.take(datagram)
            TunnelDatagram.UnknownContext -> DatagramTaken.UnknownContext
            TunnelDatagram.ContextIdCut -> DatagramTaken.Broken(Http3Violation.UdpTunnelH3.UdpTunnelContextIdCut)
            TunnelDatagram.PayloadTooLong ->
                DatagramTaken.Broken(Http3Violation.UdpTunnelH3.UdpTunnelPayloadTooLong(datagram.remaining().bytes))
        }

    override fun begins(
        type: Long,
        length: Long,
    ): CapsuleTurn<TunnelOver> = CapsuleTurn.SkipUnknown

    override fun held(capsule: ReadBuffer): CapsuleTaken<TunnelOver> = CapsuleTaken.GoOn

    override suspend fun speak(stream: QuicSendSeam): TunnelOver = awaitCancellation()

    override fun over() = into.over()
}

/** The datagrams of one tunnel, counted by whoever handles them. */
internal class UdpTunnelTally : RingTally {
    val sent = AtomicLong(0)
    val sendsDropped = AtomicLong(0)
    val sendsTooBig = AtomicLong(0)
    val received = AtomicLong(0)
    val receivesDropped = AtomicLong(0)
    val unknownContext = AtomicLong(0)

    override fun queued() = received.addAndFetch(1L).let { }

    // One of the two is lost.
    override fun queuedForTheOldest() = receivesDropped.addAndFetch(1L).let { }

    fun counts(): UdpTunnelCounts =
        UdpTunnelCounts(
            sent.load(),
            sendsDropped.load(),
            sendsTooBig.load(),
            received.load(),
            receivesDropped.load(),
            unknownContext.load(),
        )
}

/** A [TunnelCore] to one target: every UDP payload is [send]'s, and what comes out goes [into] the sink. */
internal class UdpTunnelCore(
    link: QuicLink,
    streamId: QuicStreamId,
    carried: LinkDatagrams.Negotiated,
    into: PayloadSink,
) : TunnelCore(link, streamId, carried, ToOneTarget(into)) {
    private val prefixed = SessionPrefixed(streamId.id / 4, UdpContext)

    /** Queues [payload] for the peer behind the tunnel's prefix, in place, never suspending. */
    fun send(payload: ReadBuffer): DatagramSend = send(payload, prefixed)
}

/**
 * One UDP tunnel (RFC 9298), whichever end this is: the request stream [streamId], the HTTP datagrams that belong to it, and how it ends.
 * [send] puts a UDP payload in, [form] takes what comes out, from a QUIC DATAGRAM or from a DATAGRAM capsule. Nothing here waits for a
 * datagram to be taken, in either direction: what finds no room is dropped and counted, and the connection's other streams go on.
 *
 * The coroutine that [run]s the tunnel owns its request stream; [settle] says how it ends, from any thread, and the first one counts.
 */
internal open class TunnelCore(
    private val link: QuicLink,
    val streamId: QuicStreamId,
    private val carried: LinkDatagrams.Negotiated,
    private val form: TunnelForm,
) {
    val tally: UdpTunnelTally = form.tally
    private val ending = CompletableDeferred<TunnelOver>()
    private val route = HttpDatagramRoute(streamId.id) { fromDatagram(it) }

    /** Taken by whoever hands a datagram to [form]: the connection's datagram reader, or this tunnel's stream reader. */
    private val turn = AtomicInt(FREE)

    /** The octets a UDP payload has in front of it in a QUIC DATAGRAM frame. */
    val overhead: ByteCount = VarIntCodec.encodedLength(streamId.id / 4).bytes + form.ahead

    /** The largest UDP payload the connection's datagrams carry now. It grows once the connection found that its path carries more. */
    val maxPayload: ByteCount
        get() {
            val room = carried.endpoint.maxPayload
            return if (room > overhead) minOf(room - overhead, MAX_UDP_PAYLOAD.bytes) else ByteCount.ZERO
        }

    val isOpen: Boolean get() = !ending.isCompleted

    /** The connection's datagrams of this stream come here from now on, until the tunnel ends. */
    fun begin() {
        link.datagramRoutes.add(route)
        // Registered after the route: an end that is there already runs it at once.
        ending.invokeOnCompletion {
            link.datagramRoutes.remove(route)
            form.over()
        }
        askForRoom()
    }

    /** Tells the connection that a larger datagram than its path is known to carry is wanted, so it finds out whether the path does. */
    fun askForRoom() {
        // Refused by its size before anything is encoded or queued.
        carried.encoded.send(Unit, TooLargeForAnyPath).let { }
    }

    /** Waits until a payload of [payload] finds room, or the tunnel is over. */
    suspend fun awaitRoomFor(
        payload: ByteCount,
        clock: Clock,
    ): UdpTunnelRoom {
        while (true) {
            if (!isOpen) return UdpTunnelRoom.Ended(awaitEnd())
            if (maxPayload >= payload) return UdpTunnelRoom.Enough
            askForRoom()
            clock.sleepUntil(Nanos(clock.now().raw + ROOM_LOOK_NANOS))
        }
    }

    /** How the tunnel ends: the first says it. */
    fun settle(over: TunnelOver) {
        ending.complete(over)
    }

    suspend fun awaitEnd(): End = ending.await().end

    /** How it ended: for whoever settled it, or ran it to its end. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun endNow(): End = ending.getCompleted().end

    /** Queues [payload] for the peer behind [prefixed]'s ids, in place, never suspending. */
    fun send(
        payload: ReadBuffer,
        prefixed: SessionPrefixed<ReadBuffer>,
    ): DatagramSend {
        if (ending.isCompleted) return DatagramSend.Dropped.Closed
        val sent = carried.sendDatagram(payload, prefixed)
        when (sent) {
            DatagramSend.Sent -> tally.sent
            is DatagramSend.Failed -> tally.sendsDropped
            is DatagramSend.Dropped ->
                when (sent.reason) {
                    DatagramDrop.TooBig -> tally.sendsTooBig
                    DatagramDrop.Full, DatagramDrop.Unreachable, DatagramDrop.Closed -> tally.sendsDropped
                }
        }.addAndFetch(1L).let { }
        return sent
    }

    private fun fromDatagram(lent: ReadBuffer): DatagramHandoff {
        if (ending.isCompleted) return DatagramHandoff.Dropped
        received(lent)
        return DatagramHandoff.Delivered
    }

    private fun received(datagram: ReadBuffer) {
        // The other reader is handing one over: this one is dropped rather than waited with.
        if (!turn.compareAndSet(FREE, TAKEN)) {
            tally.receivesDropped.addAndFetch(1L).let { }
            return
        }
        try {
            when (val taken = form.take(datagram)) {
                PayloadTaken.Taken -> tally.received.addAndFetch(1L).let { }
                PayloadTaken.Dropped -> tally.receivesDropped.addAndFetch(1L).let { }
                PayloadTaken.Counted -> Unit
                PayloadTaken.TargetGone -> {
                    tally.receivesDropped.addAndFetch(1L).let { }
                    settle(TunnelOver.targetGone(LinkFailures.networkGone))
                }
                DatagramTaken.UnknownContext -> tally.unknownContext.addAndFetch(1L).let { }
                is DatagramTaken.Broken -> settle(TunnelOver.violated(taken.rule))
            }
        } finally {
            turn.store(FREE)
        }
    }

    /**
     * Owns the request stream [raw] until the tunnel ends: reads its capsules, and puts the end on the wire. An error of
     * the peer that is the whole connection's is handed to [violated]. Cancelled, it resets the stream.
     */
    suspend fun run(
        raw: RawStream.Both,
        violated: suspend (Http3Violation) -> Unit,
    ) {
        try {
            coroutineScope {
                val reading = launch { readStream(raw) }
                val speaking = launch { settle(form.speak(raw.send.seam)) }
                val over = ending.await()
                reading.cancelAndJoin()
                speaking.cancelAndJoin()
                finish(raw, over.owes)
                val rule = over.end
                if (rule is Http3Violation) escalate(rule, violated)
            }
        } catch (cancelled: CancellationException) {
            settle(TunnelOver.Cancelled)
            reset(raw, Http3ErrorCode.REQUEST_CANCELLED)
            throw cancelled
        }
    }

    private suspend fun readStream(raw: RawStream.Both) {
        val capsules =
            object : TunnelCapsules {
                override fun datagram(value: ReadBuffer) = received(value)

                override fun skippedLong() {
                    tally.receivesDropped.addAndFetch(1L).let { }
                }

                override fun begins(
                    type: Long,
                    length: Long,
                ) = form.begins(type, length)

                override fun held(capsule: ReadBuffer) = form.held(capsule)
            }
        val reader = CapsuleStreamReader(raw.receive.seam, link.pool, link.clock, UdpTunnelCapsules(capsules))
        try {
            settle(reader.next())
        } finally {
            reader.release()
        }
    }

    private suspend fun finish(
        raw: RawStream.Both,
        owes: TunnelOwes,
    ) {
        when (owes) {
            TunnelOwes.Finish -> {
                // Whatever this answers, the tunnel is over: a stream or connection that is gone needs no FIN.
                raw.send.seam
                    .writeEnd()
                    .let { }
                raw.receive.stop(QuicAppErrorCode(Http3ErrorCode.NO_ERROR))
            }
            is TunnelOwes.Reset -> reset(raw, owes.code)
            TunnelOwes.Nothing -> Unit
        }
    }

    private fun reset(
        raw: RawStream.Both,
        code: Long,
    ) {
        raw.send.reset(QuicAppErrorCode(code))
        raw.receive.stop(QuicAppErrorCode(code))
    }

    private suspend fun escalate(
        rule: Http3Violation,
        violated: suspend (Http3Violation) -> Unit,
    ) {
        rule.connectionError()?.let { return violated(it) }
        if (rule is Http3Violation.Abuse.NothingButIgnored &&
            link.givenUp.count() == AfterGivingUp.ConnectionEnds
        ) {
            violated(tooManyGivenUp())
        }
    }

    private companion object {
        const val FREE = 0
        const val TAKEN = 1

        /** How often a wait for room looks: well under the second a search takes, and over what it takes the connection to hear of it. */
        const val ROOM_LOOK_NANOS = 50_000_000L
    }
}
