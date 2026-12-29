package com.ditchoom.http.h3.tunnel

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.http.h3.BehindCapsule
import com.ditchoom.http.h3.CapsuleRules
import com.ditchoom.http.h3.CapsuleStreamEnd
import com.ditchoom.http.h3.CapsuleTaken
import com.ditchoom.http.h3.CapsuleTurn
import com.ditchoom.http.h3.Http3FrameContext
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.webtransport.WebTransportWire
import com.ditchoom.quic.Bytes
import com.ditchoom.quic.QuicVarInt
import com.ditchoom.quic.SizedEncoder

// The payload of a UDP tunnel's HTTP datagram (RFC 9298 section 5): a Context ID as a varint, then, for context 0, a UDP packet's payload
// as it is. Carried in a QUIC DATAGRAM behind the Quarter Stream ID, or in a DATAGRAM capsule (RFC 9297 section 3.5).

/** The `:protocol` of a UDP tunnel's extended CONNECT. */
internal const val CONNECT_UDP = "connect-udp"

/** The field both messages of a tunnel carry (RFC 9297 section 3.4), and its value. */
internal const val CAPSULE_PROTOCOL = "capsule-protocol"
internal const val CAPSULE_PROTOCOL_ON = "?1"

/** The most a UDP packet carries. */
internal const val MAX_UDP_PAYLOAD = 65_527

/** The Context ID of UDP payloads: every other one is an extension's. */
private const val UDP_CONTEXT = 0L

/** The octets of that Context ID on the wire. */
internal const val UDP_CONTEXT_BYTES = 1

/**
 * The longest DATAGRAM capsule that is held. One is discarded as it arrives when it is longer (RFC 9298 section 5 asks for that of a payload
 * the way on does not carry): past an Ethernet frame's payload with room to spare.
 */
internal const val LONGEST_HELD_CAPSULE = 2_048L

/** A UDP payload as a tunnel's datagram carries it: Context ID 0 in front of it. The payload is read in place and never moved. */
internal object UdpContext : Encoder<ReadBuffer> {
    override fun encode(
        buffer: WriteBuffer,
        value: ReadBuffer,
        context: EncodeContext,
    ) {
        buffer.writeByte(UDP_CONTEXT.toByte())
        Bytes.encode(buffer, value, context)
    }
}

/** A datagram larger than any path carries: refused before it is encoded, and the connection hears that a larger size is wanted. */
internal object TooLargeForAnyPath : SizedEncoder<Unit> {
    override fun encode(
        buffer: WriteBuffer,
        value: Unit,
        context: EncodeContext,
    ) = Unit

    override fun encodedBytes(
        value: Unit,
        context: EncodeContext,
    ): Int = MAX_UDP_PAYLOAD
}

/** What a tunnel's datagram turned out to be. */
internal enum class TunnelDatagram {
    /** A UDP packet's payload: the buffer stands at it. */
    Payload,

    /** Another context's, which nobody registered: dropped (RFC 9298 section 5). */
    UnknownContext,

    /** It ends within its Context ID. */
    ContextIdCut,

    /** A payload no UDP packet has. */
    PayloadTooLong,
}

/** Reads the Context ID off the front of [datagram] in place. */
internal fun readContext(datagram: ReadBuffer): TunnelDatagram {
    if (datagram.remaining() < 1) return TunnelDatagram.ContextIdCut
    val context = QuicVarInt.get(datagram, datagram.position())
    if (context == QuicVarInt.NEEDS_MORE) return TunnelDatagram.ContextIdCut
    datagram.position(datagram.position() + QuicVarInt.lengthFromFirstByte(datagram[datagram.position()].toInt()))
    return when {
        context != UDP_CONTEXT -> TunnelDatagram.UnknownContext
        datagram.remaining() > MAX_UDP_PAYLOAD -> TunnelDatagram.PayloadTooLong
        else -> TunnelDatagram.Payload
    }
}

/** Takes what the capsules of a tunnel's request stream carry. */
internal interface TunnelCapsules {
    /** A DATAGRAM capsule's value, lent for the call. */
    fun datagram(value: ReadBuffer)

    /** A DATAGRAM capsule too long to be held is being skipped. */
    fun skippedLong()

    /** What becomes of any other capsule. */
    fun begins(
        type: Long,
        length: Long,
    ): CapsuleTurn<TunnelOver>

    /** One of the others that was to be held, from its type on, lent for the call. */
    fun held(capsule: ReadBuffer): CapsuleTaken<TunnelOver>
}

/** What a UDP tunnel makes of its request stream's capsules: a DATAGRAM is held and handed to [to], which says what becomes of the others. */
internal class UdpTunnelCapsules(
    private val to: TunnelCapsules,
) : CapsuleRules<TunnelOver> {
    override fun refusesFrame(type: Long): Boolean = false

    override fun begins(
        type: Long,
        length: Long,
    ): CapsuleTurn<TunnelOver> =
        when {
            type != WebTransportWire.DATAGRAM_CAPSULE -> to.begins(type, length)
            length <= LONGEST_HELD_CAPSULE -> CapsuleTurn.Hold
            else -> {
                to.skippedLong()
                CapsuleTurn.SkipKnown
            }
        }

    override fun whole(
        type: Long,
        capsules: StreamProcessor,
        header: Int,
        length: Int,
        behind: BehindCapsule,
    ): CapsuleTaken<TunnelOver> {
        if (type != WebTransportWire.DATAGRAM_CAPSULE) return capsules.readBufferScoped(header + length) { to.held(this) }
        capsules.skip(header)
        capsules.readBufferScoped(length) { to.datagram(this) }
        return CapsuleTaken.GoOn
    }

    override fun over(end: CapsuleStreamEnd): TunnelOver =
        when (end) {
            CapsuleStreamEnd.Finished -> TunnelOver.PeerFinished
            is CapsuleStreamEnd.Reset -> TunnelOver.peerReset(end.code)
            is CapsuleStreamEnd.ConnectionEnded -> TunnelOver.connectionEnded(end.end)
            is CapsuleStreamEnd.CapsuleCut -> TunnelOver.violated(Http3Violation.UdpTunnelH3.UdpTunnelCapsuleTruncated(end.bytes))
            // RFC 9114 section 4.4: DATA alone, once a CONNECT is granted.
            is CapsuleStreamEnd.FrameOutOfPlace ->
                TunnelOver.violated(Http3Violation.Placement.UnexpectedFrame(end.wireType, Http3FrameContext.MESSAGE_STREAM))
            is CapsuleStreamEnd.Framing -> TunnelOver.violated(end.violation)
        }
}
