@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.udp

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.datagram.DatagramDelivery
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramLender
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.Fragmentation
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.io.datagram.receive
import com.ditchoom.io.loop.ChannelLoopGroup
import com.ditchoom.io.loop.edge.ReadinessSeat
import com.ditchoom.io.loop.interruptPutAside
import com.ditchoom.io.offTheAndroidMainThread
import com.ditchoom.outcome.End
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.transport.datagram.CutDatagrams
import com.ditchoom.transport.datagram.DatagramCapabilities
import com.ditchoom.transport.datagram.DatagramCapability
import com.ditchoom.transport.datagram.DatagramSendOptions
import com.ditchoom.transport.datagram.DropsWhatIsCut
import com.ditchoom.transport.datagram.EcnPreference
import com.ditchoom.transport.datagram.OnePeerDatagramChannel
import com.ditchoom.transport.datagram.SocketGone
import com.ditchoom.transport.datagram.TellsWhenGone
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.net.InetSocketAddress
import java.net.PortUnreachableException
import java.net.SocketOption
import java.nio.channels.ClosedChannelException
import java.util.concurrent.atomic.AtomicReference
import java.nio.channels.DatagramChannel as NioChannel

/** 65535 − 8 (UDP header) − 20 (IPv4 header). Large enough that no real datagram is truncated. */
private val MAX_UDP_PAYLOAD: ByteCount = 65507.bytes

/**
 * JVM/Android [DatagramChannel] machinery backed by a NIO [NioChannel] — the real-socket
 * lift of the quiche `NioUdpChannel`, cleaned to the public datagram shape (RFC §7):
 *
 * - **per-packet source exposed** — `NioUdpChannel.receive` returned only a length and threw the sender
 *   away; here [receive] returns the source via [NioChannel.receive] and surfaces it as [Datagram.peer].
 * - **1-entry `lastDest` cache dropped** — an addressed send extracts the destination's owned
 *   [InetSocketAddress] with a field read ([SocketAddress.toInetSocketAddress]); no reconstruction to
 *   amortize (RFC §4).
 * - **control plane wired to the platform ceiling** — ECN/DSCP via `IP_TOS` and DF via `IP_DONTFRAGMENT`
 *   where [NioChannel.supportedOptions] offers them; capabilities are computed from that set (§7.1),
 *   never assumed. NIO cannot read receive-side ancillary data, so all read-side control fields degrade
 *   to their §7.2 typed absent states.
 *
 * The addressing mode is fixed at construction, in the type: [OnePeerNioDatagramChannel] (fixed peer,
 * no destination parameter) vs [AnyPeerNioDatagramChannel] (every send names its destination). This
 * core holds only the mode-agnostic machinery — receive loop, control-plane appliers, lifecycle — and
 * deliberately implements neither send refinement.
 *
 * Cancellation-correct: the channel is non-blocking, and a receive or a full send that must wait does so
 * on the channel's [ReadinessSeat], on one of the process's shared loops ([ChannelLoopGroup.shared], the
 * same threads TCP uses). The caller suspends; no thread is parked for this channel, the loop resumes
 * the caller through its own dispatcher, and cancelling the wait leaves the socket open (a blocking
 * `receive()` would `ClosedByInterruptException` it). A `Selector` is only ever selected by its loop's
 * platform thread: never on `Dispatchers.IO` and never on a virtual thread.
 *
 * Not thread-safe; confine [receive] and `send` each to one coroutine, per [DatagramChannel]'s contract.
 * [close] may come from any thread and never waits for either: see [SocketCalls].
 */
@ExperimentalDatagramApi
internal abstract class NioDatagramChannelCore(
    protected val channel: NioChannel,
    private val receiveBufferSize: ByteCount = MAX_UDP_PAYLOAD,
    private val bufferFactory: BufferFactory = defaultDatagramBufferFactory,
) : TellsWhenGone,
    DropsWhatIsCut {
    override val gone = SocketGone()

    override val cut = CutDatagrams(receiveBufferSize)

    /** Open, or closed and why: [End.WeClosed] by [close], [End.Threw] when the loop died under it. */
    private val life = AtomicReference<Life>(Life.Open)

    private val closed: Boolean get() = life.get() !== Life.Open

    /** Every `receive`, `send` and `write` on [channel] runs inside this, and its close goes through it. */
    private val socketCalls =
        SocketCalls {
            val _ = runCatching { channel.close() }
            // The channel is closed now, on whichever thread ran this: the loop is told to drop its key (see ReadinessSeat.channelClosed),
            // and the JDK gives the descriptor back as it does.
            seat.channelClosed(gone::tell)
        }

    /** Where a receive or a send waits for readiness. A process that can have no loop has no channel: its opener closes the socket and types why. */
    private val loop = ChannelLoopGroup.shared.next { throw it }
    private val seat = ReadinessSeat(channel, loop) { stopped -> end(End.Threw(stopped.cause)) }

    val isOpen: Boolean get() = !closed && channel.isOpen

    /** Raw UDP: a datagram may be lost, reordered or duplicated. */
    val delivery: DatagramDelivery = DatagramDelivery.Raw

    /** The classic UDP payload ceiling (65535 − 8 UDP − 20 IP). Path-MTU/PMTUD is a consumer concern. */
    val maxPayload: ByteCount = MAX_UDP_PAYLOAD

    // Control-plane options resolved reflectively from what THIS socket actually supports
    // (DatagramChannel.supportedOptions(), the §7.1 matrix). Matching by name keeps
    // commonJvmMain free of a hard compile-time dependency on JDK-19+ / Android-version-specific option
    // constants, so the shared source set compiles and degrades correctly on every JVM and Android level.
    private val supportedOptions: Set<SocketOption<*>> = channel.supportedOptions()

    private fun optionNamed(name: String): SocketOption<*>? = supportedOptions.firstOrNull { it.name() == name }

    private val ipTosOption: SocketOption<*>? = optionNamed("IP_TOS")
    private val dontFragmentOption: SocketOption<*>? = optionNamed("IP_DONTFRAGMENT")

    val capabilities: DatagramCapabilities =
        DatagramCapabilities {
            // NIO exposes no receive-side ancillary data (no recv cmsg), no unicast TTL option (only IP_MULTICAST_TTL) and no
            // IP_PKTINFO, so those stay absent; SendBuffers stays AnyBuffer: DatagramChannel.send accepts a heap ByteBuffer
            // and copies it into a direct one internally, slower but never fatal.
            if (ipTosOption != null) {
                present(DatagramCapability.EcnSend)
                present(DatagramCapability.DscpSend)
            }
            if (dontFragmentOption != null) present(DatagramCapability.DontFragment)
        }

    // IP_TOS / IP_DONTFRAGMENT are socket-wide on NIO (there is no per-datagram ancillary send path), so
    // apply only on change to avoid a redundant setsockopt on every send.
    // Volatile: the loop applies them for a hand-off while a later off-main send may apply them from its own thread.
    @Volatile
    private var appliedTos = Int.MIN_VALUE

    @Volatile
    private var appliedDontFragment = false

    private fun applyControlPlane(options: DatagramSendOptions) {
        val tosOpt = ipTosOption
        val dscpCode = options.dscp.codeOr(NO_DSCP)
        // The option is the socket's from then on: a send that asks for no mark takes the one of the send before it back.
        val asks = options.ecn != EcnPreference.OsDefault || dscpCode != NO_DSCP
        if (tosOpt != null && (asks || appliedTos != Int.MIN_VALUE)) {
            val dscpBits = if (dscpCode != NO_DSCP) dscpCode else 0
            val ecnBits = if (options.ecn != EcnPreference.OsDefault) options.ecn.codepoint else 0
            val tos = (dscpBits shl 2) or ecnBits
            if (tos != appliedTos) {
                @Suppress("UNCHECKED_CAST")
                runCatching { channel.setOption(tosOpt as SocketOption<Int>, tos) }.onSuccess { appliedTos = tos }
            }
        }
        val dfOpt = dontFragmentOption
        val dontFragment = options.fragmentation == Fragmentation.Forbidden
        if (dfOpt != null && dontFragment != appliedDontFragment) {
            @Suppress("UNCHECKED_CAST")
            runCatching { channel.setOption(dfOpt as SocketOption<Boolean>, dontFragment) }
                .onSuccess { appliedDontFragment = dontFragment }
        }
    }

    /**
     * The endpoint's one receive buffer: allocated by the first receive, reused by every later one, freed at close. One byte larger than
     * the largest datagram asked for: the JDK cuts a longer one without a word, and a buffer that is full to that byte is how it shows.
     * The byte has to follow the others: `receive` takes one buffer, and the scattering `read` answers 0 for an empty datagram as for
     * none. So a pool serves a size that is exactly one of its classes from the class above, once an endpoint; any other size, the
     * default among them, stays in its class.
     */
    private val scratch = ScratchCell(bufferFactory, receiveBufferSize + 1.bytes)
    private val lender = DatagramLender()
    private val failedReads = FailedReads()

    val inARow = InlineRun()

    /** What a receive heard of a peer that cannot be reached, for the next send to tell. */
    private val absentPeer = AbsentPeer()

    /** The last source seen: a sender's next datagram names the same one, so its wrapper is made once. */
    private var lastPeer = InternedJvmSocketAddress(InetSocketAddress(0))

    /** Off the Android main thread, where even a non-blocking `recvfrom` is a violation: see [offTheAndroidMainThread]. */
    suspend fun receiveStep(handler: DatagramHandler): ReceiveStep = offTheAndroidMainThread { receiveInPlace(handler) }

    private suspend fun receiveInPlace(handler: DatagramHandler): ReceiveStep {
        while (true) {
            when (val now = life.get()) {
                is Life.Closed -> return now.result
                Life.Open -> Unit
            }
            // The read below may not suspend at all, so it is not the cancellation point the wait always was: check here, as
            // entering the wait did.
            currentCoroutineContext().ensureActive()
            // Datagrams passed over below count as well. Before the scratch and the read: a cancellation met here holds neither.
            if (inARow.owesTurn()) inARow.giveTurn()
            when (scratch.acquire()) {
                ScratchCell.Acquired.Held -> Unit
                ScratchCell.Acquired.Retired -> return closedResult()
                ScratchCell.Acquired.Overlapped -> return ReceiveStep.Overlapped
            }
            try {
                val buffer = scratch.buffer
                val byteBuffer = (buffer.unwrapFully() as BaseJvmBuffer).byteBuffer
                byteBuffer.clear()
                // The channel is non-blocking, so read first: a datagram already queued (the common case under load) costs
                // one syscall and no wait. Only an empty socket waits for readiness. Both modes receive via
                // channel.receive(): on a connected socket the reported sender IS the connected peer (value-equal via
                // InternedJvmSocketAddress).
                val sender =
                    try {
                        socketCalls.during { interruptPutAside { channel.receive(byteBuffer) } } as InetSocketAddress?
                    } catch (e: ClosedChannelException) {
                        throw e
                    } catch (e: IOException) {
                        when (val says = readRefusalOf(e).onARead()) {
                            // An earlier send to the connected peer drew an ICMP answer, which the host reports once, on this read or on
                            // a send, whichever comes first. It says nothing about what comes next: a peer that restarted on the same
                            // port is still heard. That the peer cannot be reached is kept for the next send, which answers it as the
                            // contract says (Unreachable), as it does where the host reports on the send. This read goes on.
                            is ReadSays.Notice -> {
                                if (says.why is DatagramRefusal.PeerRefusal.Unreachable) absentPeer.heard()
                                continue
                            }
                            is ReadSays.NotNow -> {
                                if (says.refusal != DatagramRefusal.NotNow.WouldBlock) {
                                    failedReads.rest(says.refusal)
                                    continue
                                }
                                null
                            }
                            is ReadSays.Ends -> throw e
                        }
                    }
                if (sender == null) {
                    // The buffer is the endpoint's own, so holding it across the wait costs nothing; retire at close frees it
                    // when this receive lets go.
                    seat.awaitIncoming()
                    continue // re-check closed, then read what woke us
                }
                // Port 0 is no address a caller could answer: passed over, as on the other platforms.
                if (sender.port == 0) {
                    inARow.answered()
                    continue
                }
                failedReads.took()
                absentPeer.landed()
                // Full: a datagram there was no room for. Its rest is gone, so it is no datagram of the peer's.
                if (!byteBuffer.hasRemaining()) {
                    inARow.answered()
                    cut.drop()
                    continue
                }
                val length = byteBuffer.position()
                // Expose exactly the received datagram as the readable window [0, length).
                buffer.position(0)
                buffer.setLimit(length)
                if (!lastPeer.isOf(sender)) lastPeer = InternedJvmSocketAddress(sender)
                return lender.lend(buffer, lastPeer, Ecn.Unknown, LocalAddress.Unknown, HopLimit.Unknown, handler)
            } catch (_: ClosedChannelException) {
                // close() races a receive: the channel (or its key on the loop) can be gone by the time the receive reads or
                // registers. The contract is that a receive on a closed channel *yields* Closed, so this must not escape as
                // an exception: a caller draining in a loop would take a spurious failure purely from shutdown ordering.
                return closedResult()
            } finally {
                scratch.release()
            }
        }
    }

    /**
     * One send, and nothing after its one write: the socket took the datagram, or it did not and says why. Never waits, so it is as
     * safe on the Android main thread as anywhere: there, where StrictMode's default policy turns even a non-blocking `sendto` into
     * a `NetworkOnMainThreadException`, the one write runs with that check lifted and the app's policy put back after it
     * ([permittingNetworkOnAndroidMain]). Every thread gets the true answer at once.
     *
     * The caller's buffer is borrowed: the JDK's write advances the cursor of the java.nio buffer it is given, so the cursor is put
     * back where it was after the write and a send does not consume. It writes the buffer itself rather than a slice of it: a slice
     * is an object per send, and `ReadBuffer.slice()` on a pooled payload would pin a chunk out of the pool as well. A reason that is
     * not a drop is a [DatagramSend.Failed].
     */
    protected fun transmitToPeer(
        payload: ReadBuffer,
        options: DatagramSendOptions,
    ): DatagramSend = transmit(payload, options) { interruptPutAside { channel.write(it) } }

    /** [transmitToPeer] for an any-peer send: the datagram goes to [to]. */
    protected fun transmitTo(
        payload: ReadBuffer,
        options: DatagramSendOptions,
        to: InetSocketAddress,
    ): DatagramSend = transmit(payload, options) { interruptPutAside { channel.send(it, to) } }

    private inline fun transmit(
        payload: ReadBuffer,
        options: DatagramSendOptions,
        write: (java.nio.ByteBuffer) -> Int,
    ): DatagramSend {
        if (closed) return DatagramSend.Dropped.Closed
        // A read took the host's report of the absent peer (Windows): this send is the one that tells it, once.
        if (absentPeer.take() == AbsentPeer.Word.CannotBeReached) {
            return jvmSendErrorOf(PortUnreachableException(), attempted = 0.bytes, limit = maxPayload).answer()
        }
        val length = payload.remaining()
        // Parity guard. NIO reports an oversized datagram as an IOException carrying no errno, only its strerror phrase, which
        // jvmSendErrorOf also recognizes: this keeps the JVM reporting the same drop for the same condition every other backend
        // does, without a syscall to find out.
        if (length.bytes > maxPayload) return DatagramSend.Dropped.TooBig
        val storage = payload.unwrapFully()
        // An application's own buffer may show no memory the JDK can send from: its bytes are read into one that does.
        val copy = if (storage is BaseJvmBuffer) ReadBuffer.EMPTY_BUFFER else copied(payload)
        val bytes = ((if (storage is BaseJvmBuffer) storage else copy.unwrapFully()) as BaseJvmBuffer).byteBuffer
        val start = bytes.position()
        val written =
            try {
                socketCalls.during {
                    permittingNetworkOnAndroidMain {
                        applyControlPlane(options)
                        familyRefusalsAsIo { write(bytes) }
                    }
                }
            } catch (_: ClosedChannelException) {
                return DatagramSend.Dropped.Closed
            } catch (e: IOException) {
                return jvmSendErrorOf(e, attempted = length.bytes, limit = maxPayload).answer()
            } finally {
                bytes.position(start)
                copy.freeIfNeeded()
            }
        // A zero return is a socket with no room right now: nothing was sent and the payload is untouched.
        return if (written > 0) DatagramSend.Sent else DatagramSend.Dropped.Full
    }

    /** What [payload] has left, in memory of the channel's factory; [payload] stays where it was. */
    private fun copied(payload: ReadBuffer): ReadBuffer {
        val start = payload.position()
        val copy = bufferFactory.allocate(payload.remaining().bytes)
        copy.write(payload)
        payload.position(start)
        copy.resetForRead()
        return copy
    }

    /**
     * Ends the channel at once, without waiting. Its port is free a moment later, not on return: once the channel has
     * waited on its loop it is registered with the loop's selector, and the JDK closes a registered channel's
     * descriptor only when that selector next selects (on the loop, the turn this close wakes). A caller that binds the
     * same port again at once can see `BindException`; `RegisteredChannelCloseTests` pins that JDK behaviour.
     * [gone] tells when it is free.
     */
    fun close() = end(LinkFailures.weClosed)

    /** Any thread, first call only: waits end, the loop lets go of the key, and the channel closes. */
    private fun end(how: End) {
        if (!life.compareAndSet(Life.Open, Life.Closed(DatagramReceipt.Closed(how)))) return
        seat.close()
        failedReads.close()
        socketCalls.close()
        scratch.retire()
    }

    private fun closedResult(): DatagramReceipt.Closed =
        when (val now = life.get()) {
            is Life.Closed -> now.result
            Life.Open -> DatagramReceipt.Closed()
        }

    /** Whether the channel is still open; a closed one keeps the one result every later receive returns. */
    private sealed interface Life {
        data object Open : Life

        class Closed(
            val result: DatagramReceipt.Closed,
        ) : Life
    }
}

/**
 * The **one-peer** mode of the NIO channel: what [UdpSocket.connect] returns. The kernel routes every datagram to the peer fixed
 * at `connect()` time, so a send takes no destination.
 */
@ExperimentalDatagramApi
internal class OnePeerNioDatagramChannel(
    channel: NioChannel,
    override val peer: SocketAddress,
    override val localAddress: LocalAddress,
    receiveBufferSize: ByteCount = MAX_UDP_PAYLOAD,
    bufferFactory: BufferFactory = defaultDatagramBufferFactory,
) : NioDatagramChannelCore(channel, receiveBufferSize, bufferFactory),
    OnePeerDatagramChannel {
    override fun send(
        payload: ReadBuffer,
        options: DatagramSendOptions,
    ): DatagramSend = transmitToPeer(payload, options)
}

/**
 * The **any-peer** mode of the NIO channel: what [UdpSocket.bind] returns. Every send names its destination; [localAddress] is
 * plainly non-null (bind fails fast on getsockname failure).
 */
@ExperimentalDatagramApi
internal class AnyPeerNioDatagramChannel(
    channel: NioChannel,
    override val localAddress: SocketAddress,
    receiveBufferSize: ByteCount = MAX_UDP_PAYLOAD,
    bufferFactory: BufferFactory = defaultDatagramBufferFactory,
) : NioDatagramChannelCore(channel, receiveBufferSize, bufferFactory),
    AnyPeerDatagramChannel {
    override fun send(
        to: SocketAddress,
        payload: ReadBuffer,
        options: DatagramSendOptions,
    ): DatagramSend = transmitTo(payload, options, to.toInetSocketAddress())
}
