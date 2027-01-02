@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlinx.coroutines.DelicateCoroutinesApi::class,
    // CloseableCoroutineDispatcher is experimental, and recvDispatcher is exposed (internal) to the handoff tests.
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
    // Job.invokeOnCompletion(onCancelling): the one synchronous hook that runs when a receiver is cancelled.
    kotlinx.coroutines.InternalCoroutinesApi::class,
)

package com.ditchoom.udp

import com.ditchoom.address.IpFamily
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.datagram.DatagramDelivery
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramLender
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.outcome.End
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.transport.datagram.CutDatagrams
import com.ditchoom.transport.datagram.DatagramCapabilities
import com.ditchoom.transport.datagram.DatagramCapability
import com.ditchoom.transport.datagram.DatagramSendOptions
import com.ditchoom.transport.datagram.DropsWhatIsCut
import com.ditchoom.transport.datagram.SocketGone
import com.ditchoom.transport.datagram.TellsWhenGone
import com.ditchoom.transport.stagedIfManaged
import com.ditchoom.udp.nw.UDP_RECV_CUT
import com.ditchoom.udp.nw.udp_recv_with_destination
import com.ditchoom.udp.nw.udp_report_destination
import com.ditchoom.udp.nw.udp_send_from
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CArrayPointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toCPointer
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.withContext
import platform.posix.EAGAIN
import platform.posix.EINTR
import platform.posix.EWOULDBLOCK
import platform.posix.F_GETFL
import platform.posix.F_SETFL
import platform.posix.MSG_DONTWAIT
import platform.posix.O_NONBLOCK
import platform.posix.POLLHUP
import platform.posix.POLLIN
import platform.posix.POLLNVAL
import platform.posix.SOL_SOCKET
import platform.posix.SO_ERROR
import platform.posix.close
import platform.posix.errno
import platform.posix.fcntl
import platform.posix.getsockopt
import platform.posix.memset
import platform.posix.pipe
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.read
import platform.posix.sendto
import platform.posix.sockaddr_storage
import platform.posix.write
import kotlin.concurrent.AtomicReference

/**
 * Apple (K/N) [AnyPeerDatagramChannel] backed by blocking POSIX `recvmsg`/`sendto`/`sendmsg` — the
 * lift of the quiche `AppleUdpServerChannel`, reshaped to the public datagram trichotomy. Per-packet
 * source is recovered from `recvmsg` and surfaced as [Datagram.peer]; every send names its destination (the
 * addressed refinement requires `to`, so a destination-less send is unrepresentable); the quiche
 * `lastDest` cache is dropped (the send target materializes from [SocketAddress] primitives into a
 * `memScoped` scratch, RFC §4). [localAddress] is plainly non-null: `UdpSocket.bind` fails fast on a
 * getsockname failure before constructing this channel.
 *
 * ## Why nothing here closes a descriptor another party can still reach
 *
 * The blocking syscalls run on a dedicated single-thread dispatcher, so a [close] concurrent with a
 * [receive] has three things to get right: the dispatcher must not be closed under a hop, the socket
 * descriptor must not be closed under a syscall, and a parked receiver must still be woken. All three
 * are one question — *who is genuinely last out* — and [LastOutHandoff] answers it in a single CAS.
 *
 *  - Every party that touches the descriptor is admitted first: [receive] and [send] via
 *    [LastOutHandoff.enter], [close] via [LastOutHandoff.close], which counts the closer in for the
 *    same reason (it has to reach the wake pipe). Each leaves through [LastOutHandoff.exit], and the
 *    one that empties a closed word releases *everything* — socket, both pipe ends, dispatcher.
 *    "Every party" includes the ones that are not on this class: [MulticastPosixUdpDatagramChannel]
 *    delegates its data plane here and `setsockopt`s the same descriptor, so it borrows it through
 *    [withDescriptor] rather than holding the number itself.
 *  - [close] therefore never closes the socket. Waking a parked receiver is the [WakePipe]'s job: the
 *    receive loop `poll`s both
 *    descriptors and calls `recvmsg` only when the *socket* is readable, and [close] writes one byte
 *    to the pipe. A receiver woken by that byte answers [DatagramReceipt.Closed] —
 *    never a datagram, and never a `recvmsg` on a number some later `socket()`/`open()` has recycled
 *    (which reads another socket's datagram and delivers it as a valid-looking `Received`).
 *  - Darwin leaves no cheaper wake: `shutdown()` on an *unconnected* UDP socket is `ENOTCONN`, so the
 *    usual "shutdown to wake, close later" ordering does not apply here.
 *
 * The wake byte is never read back. One byte written once (the CAS admits exactly one closer) leaves
 * the read end permanently readable, so every receiver inside `poll` — and any that reaches it later,
 * before its own [LastOutHandoff.enter] is refused — sees the close, level-triggered, with no timed
 * window and no second latch.
 *
 * The recv sockaddr scratch is per-call (`memScoped`), so a concurrent [close] never races a shared
 * write buffer. Not thread-safe: confine [receive]/[send] each to one coroutine ([DatagramChannel]'s contract).
 *
 * Control plane: the two address halves. Each datagram reports the address it was sent to
 * ([Datagram.localAddress], from `IP_PKTINFO` / `IPV6_PKTINFO`), and a send naming
 * [DatagramSendOptions.source] leaves from it or fails typed ([DarwinSourcePinning]) — which is what
 * lets one wildcard socket answer each client from the address it dialled. The rest of the Darwin
 * ceiling (`IP_TOS`/`IP_DONTFRAG`/`IP_RECVTOS`) is not wired: those read fields are their typed absent
 * states and those send fields no-ops.
 *
 * @param beforeDispatch Test seam for the close-under-receive window: runs on every receive iteration after this
 *   receiver has been admitted and before it hops onto [recvDispatcher]. Production leaves the no-op
 *   default; `PosixUdpReceiveCloseHandoffTests` and `PosixUdpCloseNeverUnderAReaderTests` park a
 *   receiver here and run `close()` around it.
 */
@ExperimentalDatagramApi
internal class PosixUdpDatagramChannel(
    private val fd: Int,
    override val localAddress: SocketAddress,
    private val receiveBufferSize: ByteCount = MAX_UDP_PAYLOAD,
    private val bufferFactory: BufferFactory = defaultDatagramBufferFactory,
    private val beforeDispatch: suspend () -> Unit = {},
) : AnyPeerDatagramChannel,
    TellsWhenGone,
    DropsWhatIsCut {
    /** Who releases the descriptors and the dispatcher — the last party out — in one CAS; see [LastOutHandoff]. */
    private val handoff = LastOutHandoff()

    override val gone = SocketGone()

    override val cut = CutDatagrams(receiveBufferSize)

    /**
     * The endpoint's one receive buffer: allocated by the first receive, reused by every later one, freed at close. Declared before the
     * pipes: it asks the caller's factory, whose failure must not leave them open behind a constructor that never returns.
     */
    private val scratch = ScratchCell(bufferFactory.stagedIfManaged(), receiveBufferSize)

    // Declared before recvDispatcher on purpose: a pipe() this process cannot satisfy must not leave a
    // dispatcher thread running behind a constructor that never returns.
    private val wake = WakePipe.openOrClose()

    /**
     * Ends a receiver's `poll` when its coroutine is cancelled, leaving the socket open: a socket is not
     * always its reader's to close (a connection riding a port another party owns cancels its reader
     * and must leave the port serving). Non-blocking at both ends, and drained by the receiver it wakes.
     */
    private val interrupt = WakePipe.openOrClose(wake.readEnd, wake.writeEnd, nonBlocking = true)

    /** `internal` only so the handoff tests can prove it is closed once the channel is; not an API. */
    internal val recvDispatcher = newSingleThreadContext("apple-udp-recv-$fd")

    override val isOpen: Boolean get() = !handoff.closed

    /** Raw UDP: a datagram may be lost, reordered or duplicated. */
    override val delivery: DatagramDelivery = DatagramDelivery.Raw

    override val maxPayload: ByteCount = MAX_UDP_PAYLOAD

    /** Decides and checks the source a send names; see [DarwinSourcePinning]. */
    private val sourcePinning = DarwinSourcePinning()

    /**
     * The two address halves: each datagram reports the address it was sent to when the kernel accepted the
     * request to say so, and a send leaves from a named source through `IP_PKTINFO`/`IPV6_PKTINFO`.
     */
    override val capabilities: DatagramCapabilities =
        DatagramCapabilities {
            if (udp_report_destination(fd, if (localAddress.ip.family == IpFamily.V6) 1 else 0) == 0) {
                present(DatagramCapability.LocalAddressReceive)
            }
            present(DatagramCapability.SourceAddressSelect)
        }

    private val lender = DatagramLender()

    override val inARow = InlineRun()
    private val failedReads = FailedReads()

    /** How the channel ended, which every receive after that answers. */
    private val closedAs = AtomicReference(DatagramReceipt.Closed())
    private val closedResult: DatagramReceipt.Closed get() = closedAs.value

    override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep {
        when (scratch.acquire()) {
            ScratchCell.Acquired.Held -> Unit
            ScratchCell.Acquired.Retired -> return closedResult
            ScratchCell.Acquired.Overlapped -> return ReceiveStep.Overlapped
        }
        val payload = scratch.buffer
        val ptr = payload.nativeMemoryAccess!!.nativeAddress.toCPointer<ByteVar>()!!
        try {
            while (true) {
                // Admission, not a flag read: the CAS that observes "open" also counts this receiver
                // in, so close() sees it and hands the release to it instead of racing it to the
                // descriptor it is about to call.
                when (handoff.enter()) {
                    LastOutHandoff.Admission.Refused -> return closedResult
                    LastOutHandoff.Admission.Admitted -> Unit
                }
                var next: NextRead = NextRead.AtOnce
                val outcome: ReceiveStep? =
                    try {
                        beforeDispatch()
                        memScoped {
                            val addr = alloc<sockaddr_storage>()
                            val destination = alloc<sockaddr_storage>()
                            val watched = allocArray<pollfd>(WATCHED_DESCRIPTORS)
                            watched[SOCKET_SLOT].fd = fd
                            watched[SOCKET_SLOT].events = POLLIN.convert()
                            watched[WAKE_SLOT].fd = wake.readEnd
                            watched[WAKE_SLOT].events = POLLIN.convert()
                            watched[INTERRUPT_SLOT].fd = interrupt.readEnd
                            watched[INTERRUPT_SLOT].events = POLLIN.convert()
                            memset(addr.ptr, 0, sizeOf<sockaddr_storage>().convert())
                            // The blocking wait cannot see cancellation, so cancellation is made to reach
                            // it: the handler writes the interrupt pipe, poll returns, and the hop back
                            // throws the CancellationException.
                            val onCancel =
                                currentCoroutineContext().job.invokeOnCompletion(onCancelling = true, invokeImmediately = true) {
                                    interruptReceiver()
                                }
                            val step =
                                try {
                                    withContext(recvDispatcher) {
                                        pollThenReceive(watched, ptr, payload.capacity, addr.ptr, destination.ptr)
                                    }
                                } finally {
                                    onCancel.dispose()
                                }
                            when (step) {
                                is Step.Woken -> closedResult
                                // A wake whose receiver was not cancelled: one left over from an earlier
                                // receive's cancellation. Wait again.
                                is Step.Interrupted -> null
                                // Negated: OsError carries a *negative* errno (that is what
                                // the Linux backend's io_uring `res` already is). Darwin's `recvfrom`
                                // returns a bare -1, which names nothing, so the errno is read instead.
                                is Step.Failed ->
                                    when (val says = posixReadRefusal(step.errno).onARead()) {
                                        // Word of an earlier datagram, not of this socket: wait again.
                                        is ReadSays.Notice -> null
                                        // The next wait may end at once with the same error. The socket is asked whether it is gone
                                        // at all (an error that no table names may be its last): its own pending error says so.
                                        is ReadSays.NotNow ->
                                            if (pendingErrorEnds(fd)) {
                                                endedByTheSystem()
                                            } else {
                                                next = NextRead.AfterAPause(says.refusal)
                                                null
                                            }
                                        is ReadSays.Ends -> endedBy(says, step.errno)
                                    }
                                // The socket hung up or is no descriptor: the system took it, and no read undoes that.
                                is Step.Gone -> endedByTheSystem()
                                is Step.Delivered -> {
                                    failedReads.took()
                                    val peer = sockaddrToAppleSocketAddress(addr.ptr.reinterpret())
                                    if (peer == null) {
                                        null // unroutable family — skip, keep waiting
                                    } else {
                                        payload.position(0)
                                        payload.setLimit(step.bytes)
                                        // The handler runs while this receiver is still admitted: a close from inside
                                        // it waits for the leave below, as for any other party.
                                        lender.lend(payload, peer, Ecn.Unknown, arrivalAddressOf(destination), HopLimit.Unknown, handler)
                                    }
                                }
                            }
                        }
                    } finally {
                        leave()
                    }
                if (outcome != null) return outcome
                // outcome == null → retry with the same payload buffer.
                failedReads.restBefore(next)
            }
        } finally {
            scratch.release()
        }
    }

    /** The system took the socket: the channel is closed, and its owner told so. */
    private fun endedByTheSystem(): ReceiveStep = ended(LinkFailures.takenByOs)

    /** The socket's own word ended it. */
    private fun endedBy(
        says: ReadSays.Ends,
        errno: Int,
    ): ReceiveStep = ended(says.end(PlatformCode.Errno(errno)))

    private fun ended(how: End): ReceiveStep {
        closedAs.value = DatagramReceipt.Closed(how)
        close()
        return closedResult
    }

    /**
     * The address a datagram was sent to, from the `IP_PKTINFO` / `IPV6_PKTINFO` the kernel attached,
     * with this socket's port; [LocalAddress.Unknown] when it attached none. A dual-stack socket reports
     * IPv4 traffic as IPv4-mapped IPv6, the same spelling as the datagram's peer.
     */
    private fun arrivalAddressOf(destination: sockaddr_storage): LocalAddress {
        val address = sockaddrToAppleEndpoint(destination.ptr.reinterpret()) ?: return LocalAddress.Unknown
        return LocalAddress.of(AppleSocketAddress(address.ip, localAddress.port))
    }

    /**
     * What one trip through `poll` + `recvmsg` produced. A sealed answer rather than a signed count:
     * "woken by the close" and "the syscall failed" are different ends, and neither is a byte count.
     */
    private sealed interface Step {
        /** [bytes] of datagram landed in the payload, and the sockaddr scratch names its sender. */
        data class Delivered(
            val bytes: Int,
        ) : Step

        /** The wake pipe fired: [close] ran, and this receiver returns closed without a datagram. */
        data object Woken : Step

        /** The socket reports a hang-up or an invalid descriptor, which poll says unasked and which a path's error (ICMP) never sets. */
        data object Gone : Step

        /** The interrupt pipe fired and was drained: a receiver's coroutine was cancelled. */
        data object Interrupted : Step

        /** A syscall failed with this (positive) `errno`; the receive ends. */
        data class Failed(
            val errno: Int,
        ) : Step
    }

    /**
     * Waits for the socket or the wake pipe, and reads at most one datagram. Runs on [recvDispatcher];
     * every descriptor it names is one this caller was admitted to touch.
     *
     * The wake slot is consulted first, so a close always wins a race with an arriving datagram — a
     * receiver woken by [close] reports closed and never a datagram it would have to hand back. The
     * `recvfrom` carries `MSG_DONTWAIT` even though `poll` just said the socket is readable: if
     * anything drained the socket in between, the read must return to `poll` (where the wake can reach
     * it) rather than block in a syscall nothing can interrupt. `EINTR` is retried on both calls.
     */
    private fun pollThenReceive(
        watched: CArrayPointer<pollfd>,
        payload: CPointer<ByteVar>,
        capacity: Int,
        addr: CPointer<sockaddr_storage>,
        destination: CPointer<sockaddr_storage>,
    ): Step {
        while (true) {
            watched[SOCKET_SLOT].revents = 0
            watched[WAKE_SLOT].revents = 0
            watched[INTERRUPT_SLOT].revents = 0
            if (poll(watched, WATCHED_DESCRIPTORS.convert(), NO_TIMEOUT) < 0) {
                val code = errno
                if (code == EINTR) continue
                return Step.Failed(code)
            }
            if (watched[WAKE_SLOT].revents.toInt() != 0) return Step.Woken
            if (watched[INTERRUPT_SLOT].revents.toInt() != 0) {
                interrupt.drain()
                return Step.Interrupted
            }
            // Any event on the socket — readable, or an error condition poll reports unasked — is a
            // question only the syscall can answer, and its errno is the honest reason.
            val socketEvents = watched[SOCKET_SLOT].revents.toInt()
            if (socketEvents == 0) continue
            if (socketEvents and (POLLHUP or POLLNVAL) != 0) return Step.Gone
            val n = udp_recv_with_destination(fd, payload, capacity, addr, destination)
            if (n >= 0) return Step.Delivered(n)
            if (n == UDP_RECV_CUT) {
                cut.drop()
                continue
            }
            val code = errno
            // EAGAIN here means the readability poll reported is already gone: wait for it again.
            if (code == EINTR || code == EAGAIN || code == EWOULDBLOCK) continue
            return Step.Failed(code)
        }
    }

    /**
     * Lends the channel's descriptor to [block] for the duration of one call, under the same admission
     * every other party passes — a **scoped** borrow rather than an `enter()`/`exit()` pair a caller could
     * forget half of. [MulticastPosixUdpDatagramChannel] takes its whole control plane through this:
     * it delegates its data plane to this channel already, and the descriptor it `setsockopt`s is
     * this channel's, so it must be admitted like a `send` rather than reading the number out of a field.
     *
     * A borrower admitted here cannot have the descriptor released under it — [close] leaves it open and
     * hands the release to whoever is last out, exactly as for [receive]/[send] — and one that arrives
     * after [close] is [DescriptorUse.Refused] without a syscall, so it can never name a number the process
     * has since recycled. [block] may suspend; the borrow is released on the way out however it ends,
     * including on cancellation.
     */
    internal suspend fun <T> withDescriptor(block: suspend (fd: Int) -> T): DescriptorUse<T> {
        when (handoff.enter()) {
            LastOutHandoff.Admission.Refused -> return DescriptorUse.Refused
            LastOutHandoff.Admission.Admitted -> Unit
        }
        return try {
            DescriptorUse.Ran(block(fd))
        } finally {
            leave()
        }
    }

    /** What [withDescriptor] decided — a sealed answer, so "refused" is never a value the block could return. */
    internal sealed interface DescriptorUse<out T> {
        /** The caller was admitted and its block ran with the descriptor; [value] is what the block produced. */
        data class Ran<out T>(
            val value: T,
        ) : DescriptorUse<T>

        /** The channel is closed: the block never ran, and never named the descriptor. */
        data object Refused : DescriptorUse<Nothing>
    }

    /**
     * This party's departure. If it was the last one out of a closed channel, it releases the
     * descriptors and the dispatcher — and closes the dispatcher off its own thread, because
     * `MultiWorkerDispatcher.close()` joins its worker, and a caller that resumed *on* that worker
     * (only a `Dispatchers.Unconfined` caller can) would otherwise wait on itself. [NonCancellable]
     * because the usual reason control is here at all is the caller's cancellation, and a cancelled hop
     * would skip the release and leak the worker thread and three descriptors. A failing close
     * propagates: it is the caller's end-of-life report, not noise.
     */
    private suspend fun leave() {
        when (handoff.exit()) {
            LastOutHandoff.Departure.NotLast -> Unit
            LastOutHandoff.Departure.LastOut -> withContext(NonCancellable) { withContext(Dispatchers.Default) { releaseAll() } }
        }
    }

    /**
     * Closes the socket, both wake-pipe ends and the dispatcher. Reached by exactly one party — the CAS
     * that lands the word on closed-and-empty — so nothing else can be inside a syscall on any of them.
     */
    private fun releaseAll() {
        close(fd)
        gone.tell()
        close(wake.readEnd)
        close(wake.writeEnd)
        close(interrupt.readEnd)
        close(interrupt.writeEnd)
        recvDispatcher.close()
    }

    /**
     * Wakes the receiver parked in `poll`, from a cancellation handler on the cancelling thread. Admitted
     * like every other party, so the pipe cannot be released under the write; a closed channel needs no
     * interrupt, its wake pipe already fired. Never throws — it runs inside the job's completion — and a
     * full pipe already holds a pending wake. The last party out releases off this thread, which may be
     * any thread at all.
     */
    private fun interruptReceiver() {
        when (handoff.enter()) {
            LastOutHandoff.Admission.Refused -> return
            LastOutHandoff.Admission.Admitted -> Unit
        }
        try {
            interrupt.poke()
        } finally {
            when (handoff.exit()) {
                LastOutHandoff.Departure.NotLast -> Unit
                LastOutHandoff.Departure.LastOut -> GlobalScope.launch(Dispatchers.Default + NonCancellable) { releaseAll() }
            }
        }
    }

    override fun send(
        to: SocketAddress,
        payload: ReadBuffer,
        options: DatagramSendOptions,
    ): DatagramSend {
        // A sender touches the same descriptor a receiver does, so it borrows it the same way: the CAS
        // that says "still open" is what keeps close() from releasing fd under this sendto.
        when (handoff.enter()) {
            LastOutHandoff.Admission.Refused -> return DatagramSend.Dropped.Closed
            LastOutHandoff.Admission.Admitted -> Unit
        }
        try {
            return sendAdmitted(to, payload, options)
        } finally {
            leaveWithoutWaiting()
        }
    }

    /** The send itself, on the descriptor this party was admitted to. `MSG_DONTWAIT` on every path: a full socket answers EAGAIN, never blocks. */
    private fun sendAdmitted(
        to: SocketAddress,
        payload: ReadBuffer,
        options: DatagramSendOptions,
    ): DatagramSend {
        val len = payload.remaining()
        // Parity guard: the same condition reports the same drop on every backend.
        if (len.bytes > maxPayload) return DatagramSend.Dropped.TooBig
        // Decided before anything is sent: a source this socket cannot leave from is refused,
        // typed, rather than handed to a kernel that may send from it anyway.
        val pin = sourcePinning.pinFor(options.source, to)
        return payload.withNativeWindow { ptr ->
            memScoped {
                val addr = alloc<sockaddr_storage>()
                val addrLen = to.writeSockaddr(addr)
                // Check the result. A discarded send return is a datagram that vanishes between a
                // clean return and the wire: for quiche, a packet its congestion controller counts as
                // in flight but which never left the host.
                when (pin) {
                    SourcePin.OsRouting -> {
                        val sent = sendto(fd, ptr, len.convert(), MSG_DONTWAIT, addr.ptr.reinterpret(), addrLen).toLong()
                        if (sent < 0) {
                            sendErrnoToError(attempted = len.bytes, limit = maxPayload).answer()
                        } else {
                            DatagramSend.Sent
                        }
                    }
                    is SourcePin.Refused -> pin.error.answer()
                    is SourcePin.Pinned -> {
                        val source = sourceScratch()
                        val family = pin.writeSource(source)
                        val sent = udp_send_from(fd, ptr, len, addr.ptr.reinterpret(), addrLen, family, source)
                        if (sent < 0) {
                            val code = errno // before anything else can overwrite it
                            sourcePinning.sendFailure(code, pin, attempted = len.bytes, limit = maxPayload).answer()
                        } else {
                            DatagramSend.Sent
                        }
                    }
                }
            }
        }
    }

    /**
     * This party's departure, as [leave] without waiting: the last one out of a closed channel releases the descriptors and the
     * dispatcher off this thread, because a send never waits and `MultiWorkerDispatcher.close()` joins its worker.
     */
    private fun leaveWithoutWaiting() {
        when (handoff.exit()) {
            LastOutHandoff.Departure.NotLast -> Unit
            LastOutHandoff.Departure.LastOut -> GlobalScope.launch(Dispatchers.Default + NonCancellable) { releaseAll() }
        }
    }

    /**
     * Refuses every further party, wakes the ones already inside, and leaves like any of them. It does
     * **not** close the socket: waking is the pipe's job now, so the only party that closes a
     * descriptor is whichever one [leave] finds to be last out — possibly this one. So the port may still
     * be taken when this returns, for as long as a receiver takes to leave; [gone] tells when it is free.
     */
    override fun close() {
        scratch.retire()
        failedReads.close()
        when (handoff.close()) {
            LastOutHandoff.Closing.AlreadyClosed -> Unit
            LastOutHandoff.Closing.Admitted -> {
                try {
                    wake.signal()
                } finally {
                    when (handoff.exit()) {
                        LastOutHandoff.Departure.NotLast -> Unit
                        // Nobody else is inside, so nothing is on the dispatcher and this call may join
                        // its worker directly. Not wrapped — a failing close is reported, not lost.
                        LastOutHandoff.Departure.LastOut -> releaseAll()
                    }
                }
            }
        }
    }

    /**
     * A channel's self-pipe: the wake that lets [close] leave the socket descriptor alone. Both ends
     * are released by the last party out, exactly like the socket.
     */
    private class WakePipe(
        val readEnd: Int,
        val writeEnd: Int,
    ) {
        /**
         * Makes [readEnd] readable, permanently, for every receiver inside `poll`. One byte, written by
         * the one closer the CAS admits, and never read back — so the wake is level-triggered and a
         * receiver that reaches `poll` after it still sees it. `EINTR` is retried; nothing else can
         * happen here (the read end is open, this party being counted in is what keeps it open, and a
         * single byte cannot fill a pipe), so a failure is reported rather than swallowed into a
         * receiver that would park forever.
         */
        fun signal() {
            memScoped {
                val byte = alloc<ByteVar>()
                byte.value = 0
                while (true) {
                    if (write(writeEnd, byte.ptr, 1.convert()).toInt() >= 0) return
                    val code = errno
                    if (code == EINTR) continue
                    error("write() to the receive wake pipe failed: errno $code")
                }
            }
        }

        /** One byte, without blocking; a full pipe already holds a pending wake, and nothing here throws. */
        fun poke() {
            memScoped {
                val byte = alloc<ByteVar>()
                byte.value = 0
                while (write(writeEnd, byte.ptr, 1.convert()).toInt() < 0 && errno == EINTR) Unit
            }
        }

        /** Reads [readEnd] empty; it must be non-blocking. */
        fun drain() {
            memScoped {
                val scratch = allocArray<ByteVar>(DRAIN_CHUNK)
                while (true) {
                    val n = read(readEnd, scratch, DRAIN_CHUNK.convert()).toInt()
                    if (n > 0) continue
                    if (n < 0 && errno == EINTR) continue
                    return
                }
            }
        }

        companion object {
            private const val DRAIN_CHUNK = 64

            /**
             * Opens the pipe, or closes every descriptor in [owned] and throws: those are the channel's own, and a construction that
             * cannot complete must not leak them. The socket stays its opener's until the channel exists. [nonBlocking] sets `O_NONBLOCK` on both ends.
             */
            fun openOrClose(
                vararg owned: Int,
                nonBlocking: Boolean = false,
            ): WakePipe =
                memScoped {
                    val ends = allocArray<IntVar>(2)
                    if (pipe(ends) != 0) {
                        val code = errno
                        owned.forEach { close(it) }
                        throw NoWakePipe(code)
                    }
                    closeOnExec(ends[0])
                    closeOnExec(ends[1])
                    if (nonBlocking) {
                        for (end in listOf(ends[0], ends[1])) fcntl(end, F_SETFL, fcntl(end, F_GETFL) or O_NONBLOCK)
                    }
                    WakePipe(readEnd = ends[0], writeEnd = ends[1])
                }
        }
    }

    /** No descriptor was left for a pipe of the receive's wake ([errno]); the socket is the opener's to close. */
    internal class NoWakePipe(
        val errno: Int,
    ) : IllegalStateException("pipe() for the receive wake failed: errno $errno")

    companion object {
        private val MAX_UDP_PAYLOAD: ByteCount = 65507.bytes

        /** `poll` slots: the socket, its close wake, its cancellation interrupt — and the wakes are read first. */
        private const val SOCKET_SLOT = 0
        private const val WAKE_SLOT = 1
        private const val INTERRUPT_SLOT = 2
        private const val WATCHED_DESCRIPTORS = 3

        /** `poll` blocks until one of the two speaks; the wake is what ends the wait, not a deadline. */
        private const val NO_TIMEOUT = -1
    }
}

/**
 * Whether the pending error of [fd] (`SO_ERROR`, which the read of it clears) is one that ends a socket. The answer goes through the same
 * decision as a read's own errno, so an ICMP answer to an earlier send, which this error usually is, never ends it.
 */
internal fun pendingErrorEnds(fd: Int): Boolean =
    memScoped {
        val value = alloc<IntVar>()
        val length = alloc<UIntVar>()
        length.value = sizeOf<IntVar>().convert()
        if (getsockopt(fd, SOL_SOCKET, SO_ERROR, value.ptr, length.ptr) != 0) {
            posixReadRefusal(errno).onARead() is ReadSays.Ends
        } else {
            value.value != 0 && posixReadRefusal(value.value).onARead() is ReadSays.Ends
        }
    }
