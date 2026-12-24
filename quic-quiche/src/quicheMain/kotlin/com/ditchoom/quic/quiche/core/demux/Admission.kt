package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.io.loop.Counter
import com.ditchoom.io.loop.LoopOnly
import com.ditchoom.io.loop.pool.Hold
import com.ditchoom.io.loop.pool.MemoryHold
import com.ditchoom.quic.AcceptRefusal
import com.ditchoom.quic.DropReason
import com.ditchoom.quic.QUIC_ISSUED_CONN_ID_LEN
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.QuicheAccept
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.ReplySource
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.core.conn.ConnAddress
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.life.SpareId
import com.ditchoom.quic.quiche.core.observe.ServerCounts
import com.ditchoom.quic.quiche.core.udp.ArrivedOn
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.SockAddr
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.sansio.SystemEntropy

/** Whether an admission chunk left Initials that this pass may still start. */
internal enum class Admitted { Done, More }

/** How a new connection's id and original destination id are decided. */
internal sealed interface Admit {
    /** No address validation: the server picks the id and also answers to the id the client chose. */
    data object Fresh : Admit

    /** A valid NEW_TOKEN token: as [Fresh], and the client's address counts as validated (RFC 9000 §8.1.3). */
    data object Proven : Admit

    /**
     * A valid Retry token: the client already uses the id the server picked, in the packet's destination id, and has left
     * [original], the id it chose, for good (RFC 9000 section 17.2.5.2).
     */
    class Redeemed(
        val token: TokenCheck.Valid,
        val original: CidRead,
    ) : Admit
}

/** The id a connection the server starts picks for itself. */
internal sealed interface ServerId {
    /** A fresh random one. */
    data object Drawn : ServerId

    /**
     * The id of the connection [ended] names, whose handshake timed out before it completed and whose client is still
     * trying ([EndedId.HandshakeTimedOut]): the client sees one server.
     */
    class Again(
        val ended: Route<EndedId>,
        val c0: Long,
        val c1: Long,
    ) : ServerId
}

/** Whether an Initial belonged to one the backlog holds. */
internal enum class Joined { Yes, No }

/** What [Admission.accept] made. */
internal sealed interface Accepted {
    class Peer(
        val peer: ServerPeer,
        val handle: QuicheConn,
    ) : Accepted

    data object Refused : Accepted
}

/**
 * Admits, holds or drops an Initial that starts a handshake. Every such Initial is first held in the [backlog] while
 * the loop reads its socket, so reading never waits on a handshake; the loop then starts them [CHUNK] at a time
 * between socket reads, at most [AdmissionBounds.perPass] in a pass, and never more than
 * [AdmissionBounds.inProgress] at once. An Initial that names a held one's id from its address belongs to that client and
 * waits with it ([join]): one client is one connection, whatever copies of its Initials arrive in which order. The only
 * file that calls `quiche_accept`. Loop thread only.
 */
@LoopOnly
internal class Admission(
    private val api: QuicheApi,
    private val bounds: AdmissionBounds,
    val backlog: InitialBacklog,
    /** The 0-RTT that came with the held Initials. */
    val early: EarlyHold,
    private val parts: ServerParts,
    private val hooks: ServerHooks,
    private val hold: MemoryHold<*>,
    private val random: SystemEntropy,
    /** The stateless reset token of each id a connection here hands its peer. */
    private val resets: ResetTokens,
    private val counts: ServerCounts,
    /** What the server does about addresses it has not proven: it is busy, and keeps a share, only under WhenBusy. */
    validation: AddressValidation,
) {
    /** Handshakes begun and not finished; any thread that is inside one of them counts it down. */
    private val inProgress = Counter()

    /** How busy the server is with handshakes: it decides whether a new Initial needs a Retry, and whether a share is kept. */
    private val busyness = Busyness.of(validation, bounds.inProgress, counts)
    private var startedThisPass = 0
    private var chunkEnd = 0

    /** The id of the connection [accept] made last, as its route keys it. */
    val newCid = CidRead()

    fun passBegins() {
        startedThisPass = 0
        busyness.read(load())
    }

    /** Handshakes begun and not finished, and Initials held for a pass to begin them. */
    private fun load(): Long = inProgress.value() + backlog.size

    /** Whether an address that holds [shareLimit] unfinished handshakes is refused more: from three quarters of the bound on. */
    fun sharesApply(): Boolean = busyness.sharing(load())

    /** The most unfinished handshakes one address may hold once [sharesApply]: an eighth of the bound. */
    val shareLimit: Int = maxOf(1, bounds.inProgress / Busyness.END_DIVISOR)

    /** How busy the server is as of now: a Retry is owed from the busy level on. */
    fun busyLevel(): Busyness.Level = busyness.read(load())

    fun handshakesInProgress(): Long = inProgress.value()

    /** A fresh random id for an accepted connection to hand its peer, with the reset token derived for it. */
    fun spareId(): SpareId = resets.spare(random.nextLong(), random.nextLong())

    /**
     * Whether the Initial at [datagram], whose destination id is [cid] and which came [from], belongs to one the backlog
     * holds: the same id from the same address is a copy the client's timer sent, or another part of a first flight that
     * takes several datagrams. It was answered when the first was held, so it is asked nothing: it waits behind that one
     * and reaches the connection it starts. One client's Initials take at most [PER_CLIENT] slots; one past that is dropped.
     */
    fun join(
        cid: CidRead,
        datagram: NativeBytes,
        length: Int,
        from: PathKey,
        to: ArrivedOn,
        on: SocketTicket,
    ): Joined {
        val held = backlog.heldOf(cid, from)
        if (held == 0) return Joined.No
        if (held >= PER_CLIENT) counts.unknownDropped() else hold(cid, datagram, length, from, to, on)
        return Joined.Yes
    }

    /**
     * Holds the Initial at [datagram], whose destination id is [cid], which arrived on the socket [on] names, for the
     * next admission chunk, or drops it when a bound is reached. A held Initial's 0-RTT may wait with it ([early]).
     */
    fun hold(
        cid: CidRead,
        datagram: NativeBytes,
        length: Int,
        from: PathKey,
        to: ArrivedOn,
        on: SocketTicket,
    ) {
        if (full()) return counts.admissionDropped()
        when (backlog.hold(cid, datagram, length, from, to, on)) {
            Held.Yes -> counts.backlogHeld().also { early.expect(cid) }
            Held.Full -> counts.backlogDropped()
        }
    }

    /**
     * Holds 0-RTT for no connection, read while the demux was in [mode], with the held Initial its id names; drops it as
     * unknown otherwise, and always while admitting: the Initial it would wait for is being started now.
     */
    fun holdEarly(
        mode: DemuxMode,
        cid: CidRead,
        datagram: NativeBytes,
        length: Int,
        from: PathKey,
        on: SocketTicket,
    ) {
        if (mode == DemuxMode.Admitting) return counts.unknownDropped(DropReason.EarlyDataUnclaimed)
        when (early.hold(cid, datagram, length, from, on)) {
            EarlyHeld.Yes -> Unit
            EarlyHeld.No -> counts.unknownDropped(DropReason.EarlyDataUnclaimed)
        }
    }

    /** A held Initial whose id is [cid] left the backlog: the 0-RTT it held and nothing took is dropped. */
    fun settled(cid: CidRead) = repeat(early.settle(cid)) { counts.unknownDropped(DropReason.EarlyDataUnclaimed) }

    fun chunkBegins() {
        chunkEnd = minOf(bounds.perPass, startedThisPass + CHUNK)
    }

    /** Whether the chunk may take the oldest held Initial. */
    fun mayTakeMore(): Boolean = backlog.size > 0 && startedThisPass < chunkEnd && !full()

    /** After a chunk: whether this pass may still start more. */
    fun afterChunk(): Admitted {
        if (backlog.size == 0) repeat(early.clear()) { counts.unknownDropped(DropReason.EarlyDataUnclaimed) }
        return if (backlog.size > 0 && startedThisPass < bounds.perPass && !full()) Admitted.More else Admitted.Done
    }

    /** Whether held Initials wait for a later pass that may start them: this pass's count or receive time ran out. */
    fun owesPass(): Boolean = backlog.size > 0 && !full()

    /**
     * Starts a connection for the Initial at [datagram], read into [header], that came [from] and arrived [to] on the
     * socket [on] names; its id is left in [newCid]. The connection's local address is the one the Initial arrived on,
     * which every reply leaves from, by that socket. Without a Retry token its own id is [id].
     */
    fun accept(
        how: Admit,
        id: ServerId,
        datagram: NativeBytes,
        header: PacketHeader,
        from: PathKey,
        to: ArrivedOn,
        on: SocketTicket,
        scratch: DemuxScratch,
    ): Accepted {
        if (full()) {
            counts.admissionDropped()
            return Accepted.Refused
        }
        startedThisPass++
        val scidAddress: Long
        val odcidAddress: Long
        val odcidLength: Int
        when (how) {
            is Admit.Fresh, is Admit.Proven -> {
                val c0: Long
                val c1: Long
                when (id) {
                    is ServerId.Drawn -> {
                        c0 = random.nextLong()
                        c1 = random.nextLong()
                    }
                    is ServerId.Again -> {
                        c0 = id.c0
                        c1 = id.c1
                    }
                }
                scratch.pickScid(c0, c1)
                newCid.set(c0, c1, 0L, QUIC_ISSUED_CONN_ID_LEN)
                scidAddress = scratch.newScid.address
                odcidAddress = 0L
                odcidLength = 0
            }
            is Admit.Redeemed -> {
                newCid.set(header.cid.c0, header.cid.c1, 0L, QUIC_ISSUED_CONN_ID_LEN)
                scidAddress = datagram.address + header.dcidOffset
                odcidAddress = scratch.token.address + how.token.originalDcidOffset
                odcidLength = how.token.originalDcidLength
            }
        }
        val peerAddress =
            when (val encoded = hooks.encode(from)) {
                is Encoding.Encoded -> encoded.sockAddr
                is Encoding.Unencodable -> return refused(AcceptRefusal.PeerAddressUnencodable, from)
            }
        val local =
            when (to) {
                is ArrivedOn.Unreported -> ConnLocal.Bound(parts.local, parts.localKey)
                is ArrivedOn.At ->
                    when (val encoded = hooks.encode(to.local)) {
                        is Encoding.Encoded -> ConnLocal.Arrived(encoded.sockAddr, to.local)
                        is Encoding.Unencodable -> {
                            peerAddress.free()
                            return refused(AcceptRefusal.LocalAddressUnencodable, from)
                        }
                    }
            }
        val memory =
            when (val taken = PeerMemory.of(parts.factory)) {
                is PeerMemoryTake.Taken -> taken.memory
                is PeerMemoryTake.NotNative -> {
                    peerAddress.free()
                    local.free()
                    return refused(AcceptRefusal.NoMemory, from)
                }
            }
        val claim =
            when (val held = hold.acquire()) {
                is Hold.Held -> held.claim
                is Hold.AlreadyFreed -> {
                    memory.free()
                    peerAddress.free()
                    local.free()
                    return refused(AcceptRefusal.ServerClosing, from)
                }
            }
        // quiche advertises the config's token for the connection's first id, and copies it at the accept.
        resets.write(newCid.c0, newCid.c1, scratch.tokenOut, 0)
        api.configSetStatelessResetToken(parts.config, scratch.tokenOut.address)
        val made =
            api.accept(
                scidAddress,
                QUIC_ISSUED_CONN_ID_LEN,
                odcidAddress,
                odcidLength,
                local.sockAddr.address,
                local.sockAddr.length,
                peerAddress.address,
                peerAddress.length,
                parts.config,
            )
        val handle =
            when (made) {
                is QuicheAccept.Made -> made.conn
                is QuicheAccept.Refused -> {
                    memory.free()
                    peerAddress.free()
                    local.free()
                    claim.release()
                    counts.quicheRefused(from)
                    return Accepted.Refused
                }
            }
        inProgress.increment()
        counts.acceptedOne()
        counts.recvInfoBuilt()
        val address =
            ConnAddress(
                SockAddr(peerAddress.address, peerAddress.length),
                SockAddr(local.sockAddr.address, local.sockAddr.length),
                from,
                local.key,
                SendTarget.ServerReply(to = from, from = ReplySource.Recorded(local.key)),
                on,
            )
        val build = ConnBuild(parts, QuicheConnRef(api, handle), address, memory, inProgress)
        val opened = hooks.open(AcceptedPeer(from, newCid.c0, newCid.c1), build)
        return Accepted.Peer(ServerPeer(opened.conn, memory, peerAddress, local, opened, claim, build.handshake, from), handle)
    }

    private fun full(): Boolean = inProgress.value() >= bounds.inProgress

    private fun refused(
        why: AcceptRefusal,
        from: PathKey,
    ): Accepted {
        counts.acceptRefused(why, from)
        return Accepted.Refused
    }

    private companion object {
        /** Handshakes started between two reads of the socket. */
        const val CHUNK = 16

        /**
         * Initials of one client (one id from one address) held at once: a first flight of up to two datagrams, as a
         * ClientHello with a post-quantum key share takes, and the copy of each that the client's first timer sends.
         */
        const val PER_CLIENT = 4
    }
}
