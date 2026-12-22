@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.udp

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.io.datagram.DatagramDelivery
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramLender
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.stagedIfManaged
import com.ditchoom.udp.nw.nw_udp_cancel
import com.ditchoom.udp.nw.nw_udp_receive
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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import platform.Network.nw_connection_t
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
import kotlin.time.Duration.Companion.seconds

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
    private val conn: nw_connection_t,
    override val peer: SocketAddress,
    override val localAddress: LocalAddress,
    private val receiveBufferSize: ByteCount = MAX_UDP_PAYLOAD,
    private val bufferFactory: BufferFactory = defaultDatagramBufferFactory,
) : OnePeerDatagramChannel {
    private val closedFlag = AtomicInt(0)

    // Completes when NW terminally closed/failed (a receive callback delivered nil content or an error).
    // Set on the libdispatch callback thread, read on the reader coroutine.
    private val terminal = CompletableDeferred<Unit>()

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

    /**
     * Receive one datagram. The `nw_connection_receive_message` callback fires on a libdispatch (foreign)
     * thread and does the byte copy there, so the payload lifetime is fenced against it: NW runs the
     * handler exactly once (data / error / cancel), and we only return after [done] resolves, so the copy
     * is always finished before the payload is published or freed. On cancellation we cancel the
     * connection (so the callback fires with nil content — no copy) and wait non-cancellably for it before
     * unwinding, so the payload is never freed while the callback could still write into it.
     */
    override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep {
        if (closedFlag.value != 0 || terminal.isCompleted) return closedResult
        when (scratch.acquire()) {
            ScratchCell.Acquired.Held -> Unit
            ScratchCell.Acquired.Retired -> return closedResult
            ScratchCell.Acquired.Overlapped -> return ReceiveStep.Overlapped
        }
        try {
            return receiveInto(scratch.buffer, handler)
        } finally {
            scratch.release()
        }
    }

    /** The endpoint's one receive buffer: allocated by the first receive, reused by every later one, freed at close. */
    private val scratch = ScratchCell(bufferFactory.stagedIfManaged(), receiveBufferSize)
    private val lender = DatagramLender()
    private val closedResult = DatagramReceipt.Closed()

    private suspend fun receiveInto(
        payload: PlatformBuffer,
        handler: DatagramHandler,
    ): ReceiveStep {
        val dst = payload.nativeMemoryAccess!!.nativeAddress.toCPointer<ByteVar>()!!
        val done = CompletableDeferred<Int>()
        nw_udp_receive(conn) { content, _, errorCode ->
            if (content == null || errorCode != 0) {
                terminal.complete(Unit)
                done.complete(-1)
            } else {
                val available = content.length.toInt()
                val len = if (available > payload.capacity) payload.capacity else available
                if (len > 0) memcpy(dst, content.bytes, len.convert())
                done.complete(len)
            }
        }
        val n =
            try {
                done.await()
            } catch (e: CancellationException) {
                nw_udp_cancel(conn)
                awaitCallbackAfterCancel(done)
                throw e
            }
        if (n < 0) return closedResult
        payload.position(0)
        payload.setLimit(n)
        // NW reports no per-datagram read control plane. The one memcpy into [payload] (the callback's dispatch_data
        // is valid only inside the callback, on a foreign thread) is the platform boundary.
        return lender.lend(payload, peer, Ecn.Unknown, LocalAddress.Unknown, HopLimit.Unknown, handler)
    }

    /**
     * Waits for the receive callback NW owes after [nw_udp_cancel]. The wait cannot be abandoned (the
     * payload is freed after it), so a callback that is late is reported once and the wait
     * goes on. Only a stalled cancel prints.
     */
    private suspend fun awaitCallbackAfterCancel(done: CompletableDeferred<Int>) {
        withContext(NonCancellable) {
            try {
                withTimeout(CALLBACK_GRACE) { done.await() }
            } catch (_: TimeoutCancellationException) {
                println(
                    "[nw-udp] receive callback still pending ${CALLBACK_GRACE} after nw_udp_cancel, peer=$peer closed=${closedFlag.value}",
                )
                done.await()
            }
        }
    }

    /**
     * What the network said about an earlier datagram, told to the next send: the kernel's own way with a connected socket (an ICMP
     * unreachable is reported on the send after it). [DatagramSend.Sent] while nothing is waiting to be told.
     */
    private val news = AtomicReference<DatagramSend>(DatagramSend.Sent)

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
        val told = news.getAndSet(DatagramSend.Sent)
        if (told !== DatagramSend.Sent) return told
        if (inFlight.addAndGet(1) > MAX_IN_FLIGHT) {
            inFlight.addAndGet(-1)
            return DatagramSend.Dropped.Full
        }
        // nw_udp_send copies the bytes into a dispatch_data buffer synchronously, so the caller's buffer (or the native copy staged
        // for one without native memory) is safe the moment that call returns, completion or not: it is borrowed, never kept.
        payload.withNativeWindow { ptr ->
            nw_udp_send(conn, ptr, len) { errorDomain, errorCode ->
                inFlight.addAndGet(-1)
                if (errorCode != 0 && errorDomain == NW_ERROR_DOMAIN_POSIX) {
                    // The datagram was taken and the network refused it afterwards. A path that is gone is the one verdict a caller
                    // acts on, and it is told on the next send; any other refusal is a loss like any other.
                    when (sendErrnoToError(errorCode, attempted = len.bytes, limit = maxPayload)) {
                        is DatagramSendError.Unreachable, DatagramSendError.PortUnreachable -> news.value = DatagramSend.Dropped.PathGone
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
        nw_udp_cancel(conn)
    }

    companion object {
        private val MAX_UDP_PAYLOAD: ByteCount = 65507.bytes

        private val CALLBACK_GRACE = 5.seconds

        /** Datagrams NW may hold between the caller and the wire before a send is dropped as full. */
        private const val MAX_IN_FLIGHT = 128

        /** `nw_error_domain_posix` — the NW error domain whose `code` is a plain POSIX errno. */
        private const val NW_ERROR_DOMAIN_POSIX = 1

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
            val fd = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP)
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
