@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.udp

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.io.DescriptorErrno
import com.ditchoom.io.DescriptorExhaustion
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.datagram.DatagramDelivery
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramLender
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.DatagramSendError
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.io.descriptorErrnoOf
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossCause
import com.ditchoom.outcome.LossKind
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.datagram.CutDatagrams
import com.ditchoom.transport.datagram.DatagramCapabilities
import com.ditchoom.transport.datagram.DatagramSendOptions
import com.ditchoom.transport.datagram.DropsWhatIsCut
import com.ditchoom.transport.datagram.OnePeerDatagramChannel
import com.ditchoom.transport.datagram.SocketGone
import com.ditchoom.transport.datagram.TellsWhenGone
import com.ditchoom.transport.stagedIfManaged
import com.ditchoom.udp.nw.nw_udp_send
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toCPointer
import kotlinx.cinterop.value
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import platform.Foundation.NSData
import platform.posix.AF_INET
import platform.posix.IPPROTO_UDP
import platform.posix.SOCK_DGRAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_SNDBUF
import platform.posix.close
import platform.posix.getsockopt
import platform.posix.memcpy
import platform.posix.socket
import kotlin.concurrent.AtomicInt
import kotlin.concurrent.AtomicReference

/**
 * Apple (K/N) [OnePeerDatagramChannel] over an `nw_connection_t` in UDP mode — the lift of the
 * quiche `AppleNwUdpChannel`, reshaped to the public datagram trichotomy. NWConnection (not a raw POSIX
 * socket) keeps Apple's NWPath awareness (Wi-Fi↔cellular handoff) and a deterministic [close]. The peer
 * is fixed at construction (the connected refinement has no destination parameter at all), so
 * [Datagram.peer] is [peer] and `send(payload)` targets it; [localAddress] is the typed maybe-known
 * [LocalAddress] (NW may not surface one before traffic flows).
 *
 * The connection must already be `ready` at construction (see `UdpSocket.connect`). Control plane is
 * **managed** by NW — no raw ECN/DF/PKTINFO — so [capabilities] is [DatagramCapabilities.None] (§7.1
 * Apple-NW-client row); send `options` are a documented no-op and read fields are the typed absent
 * states.
 */
@ExperimentalDatagramApi
internal class NwUdpDatagramChannel(
    ready: NwUdpWire,
    /** The end of the connection, as whoever watched it until now may still tell it: it is [ready]'s failure, before this channel or after. */
    private val terminal: CompletableDeferred<Unit>,
    override val peer: SocketAddress,
    override val localAddress: LocalAddress,
    private val receiveBufferSize: ByteCount = MAX_UDP_PAYLOAD,
    private val bufferFactory: BufferFactory = defaultDatagramBufferFactory,
) : OnePeerDatagramChannel,
    TellsWhenGone,
    DropsWhatIsCut {
    /** Told when Network.framework says that the connection is cancelled; it lets go of the port a moment later and does not say when. */
    override val gone = SocketGone()

    override val cut = CutDatagrams(receiveBufferSize)

    // What [changed] reads stands before the connection that calls it: the connection is live, on its own queue, before this constructor ends.
    private val closedFlag = AtomicInt(0)
    private val closedByUs = DatagramReceipt.Closed()

    /** What every receive after the end answers. */
    private val closedAs = AtomicReference(closedByUs)
    private val closedResult: DatagramReceipt.Closed get() = closedAs.value

    private val conn = NwUdpConnection(ready, ::changed) {}

    override val isOpen: Boolean get() = closedFlag.value == 0 && !terminal.isCompleted

    // NW gives no socket fd, so unlike the POSIX path this channel cannot widen SO_SNDBUF — it is
    // stuck with Darwin's default UDP datagram ceiling. Advertising the theoretical 65507 here would
    // be a lie: a send at the advertised size fails EMSGSIZE
    // (surfaced as the POSIX-domain NW error 40). Report what the kernel will actually accept,
    // queried rather than hardcoded, since net.inet.udp.maxdgram is a tunable sysctl.
    override val maxPayload: ByteCount = darwinUdpSendCeiling()

    /** Raw UDP: a datagram may be lost, reordered or duplicated. */
    override val delivery: DatagramDelivery = DatagramDelivery.Raw

    // No control plane (NW manages ECN/DF/PKTINFO itself, §7.1). `nw_udp_send` takes a raw base pointer
    // (a payload without native memory is copied into a pooled native buffer first, so none is refused).
    override val capabilities: DatagramCapabilities = DatagramCapabilities.None

    /** On Network.framework's queue: the connection changed state. A path that is gone may come back, so only the connection's own end counts. */
    private fun changed(
        code: Int,
        domain: Int,
        errorCode: Int,
        pathStatus: Int,
        unsatisfiedReason: Int,
    ) {
        // The one wait that nothing ends: no descriptor left for the connection's socket (the connect's rule, [noDescriptorLeft]).
        if (code == NW_STATE_WAITING && domain == NW_ERROR_DOMAIN_POSIX) {
            when (val errno = descriptorErrnoOf(errorCode)) {
                is DescriptorErrno.Exhausted -> {
                    closedAs.compareAndSet(closedByUs, DatagramReceipt.Closed(withoutDescriptor(errno.exhaustion))).let { }
                    terminal.complete(Unit)
                    return
                }
                DescriptorErrno.Other -> Unit
            }
        }
        if (code != NW_STATE_FAILED && code != NW_STATE_CANCELLED) return
        endedByItself(domain, errorCode)
        if (code == NW_STATE_CANCELLED) gone.tell()
    }

    /**
     * Receive one datagram. The `nw_connection_receive_message` callback fires on a libdispatch (foreign)
     * thread and does the byte copy there, so the payload lifetime is fenced against it: whoever comes first
     * settles the receive ([Armed.Receive]), NW's answer or the channel's end, and we only return once it is settled. So the copy
     * is always finished before the payload is published or freed, and an answer that comes after the end copies nothing.
     *
     * A cancelled receive leaves the channel open: the connection is not cancelled (that is the channel's end), so the receive that is
     * armed stays armed, and the scratch buffer its callback copies into stays held for it. The next receive takes its answer ([Armed]).
     * A datagram that arrives meanwhile is the next receive's, not lost.
     */
    override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep {
        // Before the closed check: an armed receive holds the scratch buffer, which only a receive that takes it over gives back.
        when (val before = armed.getAndSet(Armed.None)) {
            is Armed.Receive -> return receiveInto(scratch.buffer, handler, before)
            Armed.None -> Unit
        }
        if (closedFlag.value != 0 || terminal.isCompleted) return closedResult
        when (scratch.acquire()) {
            ScratchCell.Acquired.Held -> Unit
            ScratchCell.Acquired.Retired -> return closedResult
            ScratchCell.Acquired.Overlapped -> return ReceiveStep.Overlapped
        }
        val payload = scratch.buffer
        return receiveInto(payload, handler, armedReceive(payload))
    }

    /** The endpoint's one receive buffer: allocated by the first receive, reused by every later one, freed at close. */
    private val scratch = ScratchCell(bufferFactory.stagedIfManaged(), receiveBufferSize)
    private val lender = DatagramLender()

    override val inARow = InlineRun()

    /** The connection is over, with Network.framework's error [code] of [domain] (0: none). It is this side's end only once [close] was called. */
    private fun endedByItself(
        domain: Int,
        code: Int,
    ) {
        if (closedFlag.value == 0) closedAs.compareAndSet(closedByUs, DatagramReceipt.Closed(failedWith(domain, code))).let { }
        terminal.complete(Unit)
    }

    /** [endedByItself], made once: a receive is armed per datagram. */
    private val connectionOver: (Int, Int) -> Unit = ::endedByItself

    private fun failedWith(
        domain: Int,
        code: Int,
    ): End {
        val said =
            when (domain) {
                0 -> return LinkFailures.lost
                NW_ERROR_DOMAIN_POSIX -> PlatformCode.Errno(code)
                else -> PlatformCode.Nw(domain, code)
            }
        return End.Lost(LossKind.Other, LossCause.Failed(IoFault.CallRejected(SocketOperation.Read, said)))
    }

    /** The end of a channel whose socket got none, [exhaustion] says why. */
    private fun withoutDescriptor(exhaustion: DescriptorExhaustion): End =
        End.Lost(LossKind.Other, LossCause.Failed(TransportFailure.Resource.DescriptorsExhausted(exhaustion)))

    private sealed interface Armed {
        data object None : Armed

        /**
         * One receive that copies its datagram into [payload]: settled once, by Network.framework's answer or by the channel's [end]. A
         * datagram [payload] has no room for settles nothing: it is dropped ([cut]), and [conn] is asked for the next.
         */
        class Receive(
            private val payload: PlatformBuffer,
            private val conn: NwUdpConnection,
            private val over: (domain: Int, code: Int) -> Unit,
            private val cut: CutDatagrams,
        ) : Armed,
            NwReceiveSink {
            /** The datagram's length, or -1 when the connection ended. */
            val done = CompletableDeferred<Int>()
            private val dst = payload.nativeMemoryAccess!!.nativeAddress.toCPointer<ByteVar>()!!
            private val settled = AtomicInt(0)

            override fun datagram(content: NSData) {
                val len = content.length.toInt()
                if (len > payload.capacity) {
                    cut.drop()
                    if (settled.value == 0) conn.receive(this)
                    return
                }
                if (!settled.compareAndSet(0, 1)) return
                if (len > 0) memcpy(dst, content.bytes, len.convert())
                done.complete(len)
            }

            override fun ended(
                domain: Int,
                code: Int,
            ) {
                over(domain, code)
                end()
            }

            fun end() {
                if (settled.compareAndSet(0, 1)) done.complete(-1)
            }
        }
    }

    /** A receive that was armed and whose caller was cancelled before its callback came: the next receive takes it over. */
    private val armed = AtomicReference<Armed>(Armed.None)

    /** The last receive that was armed, for the channel's end to settle. */
    private val last = AtomicReference<Armed>(Armed.None)

    init {
        terminal.invokeOnCompletion {
            conn.cancel()
            endReceive()
        }
    }

    /** Arms one receive of the connection that copies its datagram into [payload]. */
    private fun armedReceive(payload: PlatformBuffer): Armed.Receive {
        val receive = Armed.Receive(payload, conn, connectionOver, cut)
        // Stored before the end is read, and an end is stored before it takes the receive: one of the two sees the other.
        last.value = receive
        conn.receive(receive)
        if (closedFlag.value != 0 || terminal.isCompleted) receive.end()
        return receive
    }

    /** The channel ended: a receive that waits is answered now, whether Network.framework answers it or not. */
    private fun endReceive() {
        when (val receive = last.getAndSet(Armed.None)) {
            is Armed.Receive -> receive.end()
            Armed.None -> Unit
        }
    }

    /** Waits for [receive] and lends the datagram. The scratch buffer is held for this receive; it is given back unless the caller is cancelled. */
    private suspend fun receiveInto(
        payload: PlatformBuffer,
        handler: DatagramHandler,
        receive: Armed.Receive,
    ): ReceiveStep {
        var kept = false
        try {
            val n =
                try {
                    receive.done.await()
                } catch (e: CancellationException) {
                    // The receive stays armed, with the buffer it copies into.
                    kept = true
                    armed.value = receive
                    // A close that came in between found nothing armed: it is for this receive to give the buffer back then.
                    if (closedFlag.value != 0) closeArmed()
                    throw e
                }
            if (n < 0) return closedResult
            absentPeer.landed()
            payload.position(0)
            payload.setLimit(n)
            // NW reports no per-datagram read control plane. The one memcpy into [payload] (the callback's dispatch_data
            // is valid only inside the callback, on a foreign thread) is the platform boundary.
            return lender.lend(payload, peer, Ecn.Unknown, LocalAddress.Unknown, HopLimit.Unknown, handler)
        } finally {
            if (!kept) scratch.release()
        }
    }

    /** The channel is closed while a receive is armed and nobody waits for it: the buffer goes back once it is settled. */
    private fun closeArmed() {
        when (val waiting = armed.getAndSet(Armed.None)) {
            is Armed.Receive -> waiting.done.invokeOnCompletion { scratch.release() }
            Armed.None -> Unit
        }
    }

    /**
     * What the network said about an earlier datagram, told to the next send: the kernel's own way with a connected socket (an ICMP
     * unreachable is reported on the send after it).
     */
    private val absentPeer = AbsentPeer()

    /** Sends handed to NW whose completion has not come yet; a send past [MAX_IN_FLIGHT] is dropped as full. */
    private val inFlight = AtomicInt(0)

    override fun send(
        payload: ReadBuffer,
        options: DatagramSendOptions,
    ): DatagramSend {
        if (closedFlag.value != 0 || terminal.isCompleted) return DatagramSend.Dropped.Closed
        val len = payload.remaining()
        // Parity guard: NW reports failures in its own (domain, code) namespace, so an oversized payload would surface as a
        // platform error rather than the drop every other backend reports.
        if (len.bytes > maxPayload) return DatagramSend.Dropped.TooBig
        if (absentPeer.take() == AbsentPeer.Word.CannotBeReached) return DatagramSend.Dropped.Unreachable
        if (inFlight.addAndGet(1) > MAX_IN_FLIGHT) {
            inFlight.addAndGet(-1).let { }
            return DatagramSend.Dropped.Full
        }
        // nw_udp_send copies the bytes into a dispatch_data buffer synchronously, so the caller's buffer (or the native copy staged
        // for one without native memory) is safe the moment that call returns, completion or not: it is borrowed, never kept.
        payload.withNativeWindow { ptr ->
            nw_udp_send(conn.connection, ptr, len) { errorDomain, errorCode ->
                inFlight.addAndGet(-1).let { }
                if (errorCode != 0 && errorDomain == NW_ERROR_DOMAIN_POSIX) {
                    // The datagram was taken and the network refused it afterwards. A path that is gone is the one verdict a caller
                    // acts on, and it is told on the next send; any other refusal is a loss like any other.
                    when (sendErrnoToError(errorCode, attempted = len.bytes, limit = maxPayload)) {
                        is DatagramSendError.Unreachable, DatagramSendError.PortUnreachable -> absentPeer.heard()
                        else -> Unit
                    }
                }
            }
        }
        return DatagramSend.Sent
    }

    override fun close() {
        if (!closedFlag.compareAndSet(0, 1)) return
        scratch.retire()
        conn.cancel()
        endReceive()
        closeArmed()
    }

    companion object {
        private val MAX_UDP_PAYLOAD: ByteCount = 65507.bytes

        /** Datagrams NW may hold between the caller and the wire before a send is dropped as full. */
        private const val MAX_IN_FLIGHT = 128

        /**
         * Darwin's largest sendable UDP datagram, clamped to the protocol ceiling.
         *
         * Measured rather than hardcoded: a throwaway UDP socket's *default* `SO_SNDBUF` is exactly the
         * limit NW's own socket inherits (Darwin seeds it from the `net.inet.udp.maxdgram` tunable,
         * 9216 stock). Reading it keeps an admin who retuned the sysctl from being handed a wrong
         * number in either direction. `sysctlbyname` would say the same thing but is not bound in
         * Kotlin/Native's `platform.posix`.
         */
        private fun darwinUdpSendCeiling(): ByteCount {
            val fd = closeOnExec(noSigpipe(socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP)))
            if (fd < 0) return MAX_UDP_PAYLOAD
            return try {
                memScoped {
                    val value = alloc<IntVar>()
                    val length = alloc<UIntVar>() // socklen_t is uint32 on Darwin (no socklen_tVar alias)
                    length.value = sizeOf<IntVar>().convert()
                    val ok = getsockopt(fd, SOL_SOCKET, SO_SNDBUF, value.ptr, length.ptr) == 0
                    if (ok && value.value > 0) MAX_UDP_PAYLOAD.coerceAtMost(value.value.bytes) else MAX_UDP_PAYLOAD
                }
            } finally {
                close(fd)
            }
        }
    }
}
