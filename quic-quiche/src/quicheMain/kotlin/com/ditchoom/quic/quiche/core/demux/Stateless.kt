package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.DropReason
import com.ditchoom.quic.QUIC_ISSUED_CONN_ID_LEN
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.ReplySource
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.core.observe.ServerCounts
import com.ditchoom.quic.quiche.core.udp.ArrivedOn
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.Room
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.core.udp.replyFrom
import com.ditchoom.sansio.SystemEntropy

/** Whether a server checks and issues address-validation tokens, and with what. */
internal sealed interface Tokens {
    data object None : Tokens

    class Of(
        val tokens: AddressTokens,
        val validation: AddressValidation,
        val future: FutureTokens,
    ) : Tokens

    companion object {
        fun of(
            config: ServerConfig,
            factory: BufferFactory,
            random: SystemEntropy,
        ): Tokens {
            val validation = config.addressValidation
            val future = config.futureTokens
            val retryLifetime =
                when (validation) {
                    is AddressValidation.Off ->
                        when (future) {
                            is FutureTokens.NotIssued -> return None
                            is FutureTokens.Issued -> AddressValidation.Retry().lifetime
                        }
                    is AddressValidation.Retry -> validation.lifetime
                    is AddressValidation.WhenBusy -> validation.lifetime
                }
            val futureLifetime =
                when (future) {
                    is FutureTokens.NotIssued -> retryLifetime
                    is FutureTokens.Issued -> future.lifetime
                }
            val tokens = AddressTokens(factory, random, retryLifetime.inWholeNanoseconds, futureLifetime.inWholeNanoseconds)
            return Of(tokens, validation, future)
        }
    }
}

/** What an Initial's token says: start a connection [how], or the Initial was answered or dropped. */
internal sealed interface Screened {
    class Start(
        val how: Admit,
    ) : Screened

    data object Answered : Screened
}

/**
 * Version Negotiation, Retry, refusal and stateless reset: the packets a server answers with when it has no connection, and the
 * NEW_TOKEN tokens it hands a connection it accepted. Each reply is written straight into the loop's send batch, which
 * the pass sends with the connections' output; a batch with no room drops the reply, and the client retransmits. Each
 * reply leaves by the socket its datagram arrived on, named by that socket's ticket, from the address it arrived on, else
 * from the socket's [bound] address: so it has that socket's 4-tuple. Loop thread only.
 */
internal class Stateless(
    private val api: QuicheApi,
    val tokens: Tokens,
    private val random: SystemEntropy,
    private val resets: ResetTokens,
    private val bound: PathKey,
    private val counts: ServerCounts,
) {
    /** Answers the unsupported-version Initial at [datagram], read into [header], with a Version Negotiation at [now]. */
    fun negotiate(
        header: PacketHeader,
        datagram: NativeBytes,
        from: PathKey,
        to: ArrivedOn,
        on: SocketTicket,
        out: SendBatch,
        now: Nanos,
    ) {
        if (out.room() == Room.Full) return counts.replyDropped()
        // The reply's destination id is the packet's source id and its source id the packet's destination id.
        val written =
            api.negotiateVersion(
                datagram.address + header.scidOffset,
                header.scidLength,
                datagram.address + header.dcidOffset,
                header.dcidLength,
                out.storage.address + out.nextOffset(),
                out.limits.maxDatagramSize,
            )
        if (written <= 0) return counts.replyDropped()
        out.commit(written, now.value, SendTarget.ServerReply(to = from, from = ReplySource.Recorded(to.replyFrom(bound))), on)
        counts.negotiationSent(from)
    }

    /**
     * Refuses the version 1 Initial at [datagram], read into [header], with CONNECTION_REFUSED (RFC 9000 section 5.2.2). Nothing is
     * kept, so its client's next one is answered the same way until the server has room.
     */
    fun refuse(
        header: PacketHeader,
        datagram: NativeBytes,
        from: PathKey,
        to: ArrivedOn,
        on: SocketTicket,
        out: SendBatch,
        now: Nanos,
    ) {
        if (out.room() == Room.Full) return counts.replyDropped()
        val written =
            api.refuse(
                datagram.address + header.scidOffset,
                header.scidLength,
                datagram.address + header.dcidOffset,
                header.dcidLength,
                QUIC_V1,
                QuicError.ConnectionRefused.code,
                out.storage.address + out.nextOffset(),
                out.limits.maxDatagramSize,
            )
        if (written <= 0) return counts.replyDropped()
        out.commit(written, now.value, SendTarget.ServerReply(to = from, from = ReplySource.Recorded(to.replyFrom(bound))), on)
        counts.refusalSent(from)
    }

    /**
     * Counts as dropped the [length]-byte short-header datagram whose destination id, read into [header], no connection
     * here holds, and answers it with a stateless reset (RFC 9000 §10.3): a short header's first byte and unpredictable
     * bits, then the id's token. A reset is one byte shorter than what it answers, and at most [RESET_MAX] bytes, so it
     * amplifies nothing and two endpoints answering each other's resets stop (§10.3.3); a datagram too short for a
     * shorter reset is not answered.
     */
    fun reset(
        header: PacketHeader,
        length: Int,
        from: PathKey,
        to: ArrivedOn,
        on: SocketTicket,
        out: SendBatch,
        now: Nanos,
    ) {
        counts.unknownDropped()
        if (length <= RESET_MIN) return
        if (out.room() == Room.Full) return counts.replyDropped()
        val size = minOf(length - 1, RESET_MAX, out.limits.maxDatagramSize)
        val at = out.nextOffset()
        val storage = out.storage
        val unpredictable = size - ResetTokens.TOKEN_BYTES
        var word = 0L
        for (i in 0 until unpredictable) {
            if (i % WORD == 0) word = random.nextLong()
            storage.putByte(at + i, (word ushr (i % WORD * BITS)).toByte())
        }
        storage.putByte(at, ((storage.byteAt(at) and UNPREDICTABLE_FIRST) or SHORT_FIXED).toByte())
        resets.write(header.cid.c0, header.cid.c1, storage, at + unpredictable)
        out.commit(size, now.value, SendTarget.ServerReply(to = from, from = ReplySource.Recorded(to.replyFrom(bound))), on)
        counts.resetSent(from)
    }

    /**
     * Checks the token of the version 1 Initial at [datagram], read into [header]. A failed Retry token is dropped; an
     * absent or unproven NEW_TOKEN token is no token: a Retry when the server validates, else a fresh start.
     */
    fun screen(
        tokens: Tokens.Of,
        header: PacketHeader,
        datagram: NativeBytes,
        length: Int,
        from: PathKey,
        to: ArrivedOn,
        on: SocketTicket,
        scratch: DemuxScratch,
        now: Nanos,
        out: SendBatch,
        level: Busyness.Level,
    ): Screened {
        when (scratch.readToken(api, datagram, length)) {
            TokenRead.Refused -> counts.unknownDropped(DropReason.BadToken)
            TokenRead.Absent -> return unproven(tokens, header, datagram, from, to, on, scratch, now, out, level)
            TokenRead.Present -> {
                val checked = tokens.tokens.check(scratch.token.owner, scratch.tokenLength, now.value, header.cid, from)
                when (checked) {
                    is TokenCheck.Valid -> return Screened.Start(Admit.Redeemed(checked, originalOf(checked, scratch)))
                    is TokenCheck.Proven -> return Screened.Start(Admit.Proven)
                    is TokenCheck.Unproven -> return unproven(tokens, header, datagram, from, to, on, scratch, now, out, level)
                    is TokenCheck.Malformed, is TokenCheck.Forged, is TokenCheck.Expired -> counts.tokenDropped(from)
                }
            }
        }
        return Screened.Answered
    }

    /** The id the client chose, out of the token in [scratch] that [checked] says is good. */
    private fun originalOf(
        checked: TokenCheck.Valid,
        scratch: DemuxScratch,
    ) = CidRead().apply { read(scratch.token, checked.originalDcidOffset, checked.originalDcidLength) }

    /** An Initial with no token that proves its address (RFC 9000 §8.1.3): a Retry if the server validates, else in. */
    private fun unproven(
        tokens: Tokens.Of,
        header: PacketHeader,
        datagram: NativeBytes,
        from: PathKey,
        to: ArrivedOn,
        on: SocketTicket,
        scratch: DemuxScratch,
        now: Nanos,
        out: SendBatch,
        level: Busyness.Level,
    ): Screened =
        when (tokens.validation) {
            is AddressValidation.Off -> Screened.Start(Admit.Fresh)
            is AddressValidation.Retry -> Screened.Answered.also { retry(tokens.tokens, header, datagram, from, to, on, scratch, now, out) }
            is AddressValidation.WhenBusy ->
                when (level) {
                    is Busyness.Level.Calm -> Screened.Start(Admit.Fresh)
                    is Busyness.Level.Busy ->
                        Screened.Answered.also {
                            retry(
                                tokens.tokens,
                                header,
                                datagram,
                                from,
                                to,
                                on,
                                scratch,
                                now,
                                out,
                            )
                        }
                }
        }

    /** Answers the version 1 Initial at [datagram], which carries no token, with a Retry that carries one. */
    private fun retry(
        tokens: AddressTokens,
        header: PacketHeader,
        datagram: NativeBytes,
        from: PathKey,
        to: ArrivedOn,
        on: SocketTicket,
        scratch: DemuxScratch,
        now: Nanos,
        out: SendBatch,
    ) {
        if (out.room() == Room.Full) return counts.replyDropped()
        val c0 = random.nextLong()
        val c1 = random.nextLong()
        scratch.pickScid(c0, c1)
        val tokenLength = tokens.mint(scratch.tokenOut.owner, now.value, header.cid, c0, c1, from)
        val written =
            api.retry(
                datagram.address + header.scidOffset,
                header.scidLength,
                datagram.address + header.dcidOffset,
                header.dcidLength,
                scratch.newScid.address,
                QUIC_ISSUED_CONN_ID_LEN,
                scratch.tokenOut.address,
                tokenLength,
                QUIC_V1,
                out.storage.address + out.nextOffset(),
                out.limits.maxDatagramSize,
            )
        if (written <= 0) return counts.replyDropped()
        out.commit(written, now.value, SendTarget.ServerReply(to = from, from = ReplySource.Recorded(to.replyFrom(bound))), on)
        counts.retrySent(from)
    }

    /**
     * [handle] was just accepted from [from] as [how], before its first datagram: a client that proved its address
     * with a NEW_TOKEN token has no anti-amplification limit, and a NEW_TOKEN token for its next connection is queued.
     */
    fun accepted(
        handle: QuicheConn,
        how: Admit,
        from: PathKey,
        scratch: DemuxScratch,
        now: Nanos,
    ) {
        if (tokens !is Tokens.Of) return
        when (how) {
            is Admit.Proven -> if (api.connSetPeerAddressValidated(handle) == 0) counts.tokenProven(from)
            is Admit.Redeemed -> counts.tokenRedeemed(from)
            is Admit.Fresh -> Unit
        }
        when (tokens.future) {
            is FutureTokens.NotIssued -> Unit
            is FutureTokens.Issued -> {
                val length = tokens.tokens.mintFuture(scratch.tokenOut.owner, now.value, from)
                if (api.connSendNewToken(handle, scratch.tokenOut.address, length) == 0) counts.newTokenQueued()
            }
        }
    }

    fun free() {
        when (tokens) {
            is Tokens.None -> Unit
            is Tokens.Of -> tokens.tokens.free()
        }
        resets.free()
    }

    private companion object {
        const val QUIC_V1 = 1

        /** RFC 9000 §10.3: the first byte and 4 unpredictable bytes ahead of the token are the least a reset carries. */
        const val RESET_MIN = 1 + 4 + ResetTokens.TOKEN_BYTES

        /** A reset this long resembles a short-header packet to a 16-byte id; a longer one tells a watcher nothing more. */
        const val RESET_MAX = 64

        /** Header form 0 (short) and the fixed bit 1. */
        const val SHORT_FIXED = 0x40

        /** The first byte's bits after its form and fixed bits. */
        const val UNPREDICTABLE_FIRST = 0x3F
        const val WORD = 8
        const val BITS = 8
    }
}
