package com.ditchoom.http.h3.tunnel

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.http.h3.CapsuleTaken
import com.ditchoom.http.h3.CapsuleTurn
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.UdpRelayCapsuleFault
import com.ditchoom.http.h3.isMalformedInput
import com.ditchoom.quic.QuicSendSeam
import com.ditchoom.quic.QuicVarInt

/**
 * The datagrams and capsules of a relay (draft-ietf-masque-connect-udp-listen-16), read alike at both ends: a Context ID says whose a payload
 * is, or that its address stands in front of it. What is done with it is the end's own.
 */
internal abstract class RelayForm<P : RelayPeer>(
    protected val contexts: RelayContexts<P>,
) : TunnelForm {
    final override val tally = UdpTunnelTally()

    /** For the most a datagram can have in front: the context that names its peer, the first a client allocates, and an IPv6 address. */
    final override val ahead: ByteCount get() = (1 + AddressForm.V6.octets).bytes

    /** Whom a capsule names. It changes nothing. */
    protected abstract fun meet(address: SocketAddress): Met<P>

    /** A [datagram] whose own address, these bits, stands at [at]; it stands at its payload. */
    protected abstract fun named(
        hi: Long,
        lo: Long,
        port: Int,
        datagram: ReadBuffer,
        at: Int,
    ): DatagramTaken

    /** A [payload] of [peer]'s, or for it. */
    protected abstract fun payload(
        peer: P,
        payload: ReadBuffer,
    ): DatagramTaken

    /** The other end closed the context in which datagrams name their peer. */
    protected abstract fun anyoneClosed(): CapsuleTaken<TunnelOver>

    final override fun take(datagram: ReadBuffer): DatagramTaken {
        val at = datagram.position()
        val id = if (datagram.remaining() < 1) QuicVarInt.NEEDS_MORE else QuicVarInt.get(datagram, at)
        if (id == QuicVarInt.NEEDS_MORE) return DatagramTaken.Broken(Http3Violation.UdpTunnelH3.UdpTunnelContextIdCut)
        if (id == 0L) return DatagramTaken.Broken(Http3Violation.UdpTunnelH3.UdpRelayContextZero)
        datagram.position(at + QuicVarInt.lengthFromFirstByte(datagram[at].toInt()))
        return contexts.of(
            id,
            { peer -> tooLong(datagram) { payload(peer, datagram) } },
            { naming(datagram) },
            { DatagramTaken.UnknownContext },
        )
    }

    private fun naming(datagram: ReadBuffer): DatagramTaken {
        val at = datagram.position()
        val form = AddressForm.at(datagram)
        if (form == AddressForm.None) return DatagramTaken.Broken(Http3Violation.UdpTunnelH3.UdpRelayNoAddress)
        datagram.position(at + form.octets)
        val port = form.port(datagram, at)
        // UDP has no port 0 to send to or to come from.
        if (port == 0) return PayloadTaken.Dropped
        return tooLong(datagram) { named(form.hi(datagram, at), form.lo(datagram, at), port, datagram, at) }
    }

    private inline fun tooLong(
        payload: ReadBuffer,
        otherwise: () -> DatagramTaken,
    ): DatagramTaken =
        if (payload.remaining() > MAX_UDP_PAYLOAD) {
            DatagramTaken.Broken(Http3Violation.UdpTunnelH3.UdpTunnelPayloadTooLong(payload.remaining().bytes))
        } else {
            otherwise()
        }

    final override fun begins(
        type: Long,
        length: Long,
    ): CapsuleTurn<TunnelOver> =
        when {
            !RelayCapsuleType.isOne(type) -> CapsuleTurn.SkipUnknown
            length > RelayCapsule.LONGEST -> CapsuleTurn.Answer(malformed(UdpRelayCapsuleFault.Layout))
            else -> CapsuleTurn.Hold
        }

    final override fun held(capsule: ReadBuffer): CapsuleTaken<TunnelOver> {
        val said =
            try {
                RelayCapsuleCodec.decode(capsule, DecodeContext.Empty)
            } catch (e: Exception) {
                if (!isMalformedInput(e)) throw e
                return CapsuleTaken.Answer(malformed(UdpRelayCapsuleFault.Layout))
            }
        return when (val heard = contexts.heard(said, ::meet)) {
            Heard.Fine -> stillKnown(said)
            Heard.Unread -> CapsuleTaken.Answer(unread(contexts))
            is Heard.Malformed -> CapsuleTaken.Answer(malformed(heard.fault))
            is Heard.Closed ->
                when (val of = heard.context.of) {
                    ContextOf.EachNamesIts -> anyoneClosed()
                    is ContextOf.One -> {
                        // One that was refused is not offered again.
                        if (heard.context.standing == ContextStanding.Agreed) of.peer.mayBeOffered()
                        CapsuleTaken.GoOn
                    }
                }
        }
    }

    /** Who was known when [said] was heard may be forgotten by now, and whoever forgot it found no context then: it is over here. */
    private fun stillKnown(said: RelayCapsule): CapsuleTaken<TunnelOver> {
        val meaning = if (said is RelayCapsule.Assign) said.meaning else ContextMeaning.EachNamesIts
        if (meaning !is ContextMeaning.One || meet(meaning.peer) !is Met.Nobody) return CapsuleTaken.GoOn
        return if (contexts.forget(RelayPeer(meaning.peer, 0L)) ===
            Heard.Unread
        ) {
            CapsuleTaken.Answer(unread(contexts))
        } else {
            CapsuleTaken.GoOn
        }
    }

    final override suspend fun speak(stream: QuicSendSeam): TunnelOver = contexts.sayOn(stream)

    companion object {
        /** The peer reads nothing of what it asks to be told. */
        fun unread(contexts: RelayContexts<*>): TunnelOver =
            TunnelOver.violated(Http3Violation.UdpTunnelH3.UdpRelayAnswersUnread(contexts.mostUnsaid))

        private fun malformed(fault: UdpRelayCapsuleFault): TunnelOver =
            TunnelOver.violated(Http3Violation.UdpTunnelH3.UdpRelayCapsuleMalformed(fault))
    }
}
