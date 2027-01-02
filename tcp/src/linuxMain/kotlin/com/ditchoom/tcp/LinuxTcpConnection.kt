@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class, InternalIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managedMemoryAccess
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.withNativeAddress
import com.ditchoom.io.ChunkedSends
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LocalStall
import com.ditchoom.io.Portion
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.chunk.Leases
import com.ditchoom.io.chunk.MessageTurn
import com.ditchoom.io.chunk.OwnedChunks
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.chunk.WriteCounting
import com.ditchoom.io.loop.uring.Expiry
import com.ditchoom.io.loop.uring.IoUringManager
import com.ditchoom.io.loop.uring.RingCompletion
import com.ditchoom.io.loop.uring.endedByACancel
import com.ditchoom.io.loop.uring.expiryAfter
import com.ditchoom.io.loop.uring.linux.io_uring_prep_connect
import com.ditchoom.io.loop.uring.linux.io_uring_prep_poll_add
import com.ditchoom.io.loop.uring.linux.io_uring_prep_recv
import com.ditchoom.io.loop.uring.linux.sockaddr
import com.ditchoom.io.loop.uring.linux.socklen_t
import com.ditchoom.io.within
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.sansio.CloseWaits
import com.ditchoom.tcp.internal.seat.goodbyeLimit
import com.ditchoom.tcp.linux.*
import com.ditchoom.transport.AttemptVerdict
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.DialTransport
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.PeerProof
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.ScopedSends
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TlsIoPhase
import com.ditchoom.transport.TlsSetupStep
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.admitWithin
import com.ditchoom.transport.asThisDeviceSays
import com.ditchoom.transport.askedClose
import com.ditchoom.transport.closeGracefully
import com.ditchoom.transport.connectRace
import com.ditchoom.transport.endpointsOf
import com.ditchoom.transport.tls.Tls
import kotlinx.cinterop.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield
import platform.posix.EBADF
import platform.posix.ENOTCONN
import platform.posix.POLLIN
import platform.posix.POLLOUT
import platform.posix.close
import platform.posix.errno
import platform.posix.ioctl
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.TimeMark

/**
 * Client socket implementation using io_uring for async I/O with optional OpenSSL TLS.
 *
 * Uses NativeBuffer for true zero-copy I/O - no ByteArray intermediaries.
 * io_uring provides async I/O on Linux 5.1+.
 * Uses IoUringManager for proper completion dispatch.
 */
@OptIn(ExperimentalForeignApi::class)
internal class LinuxTcpConnection(
    /** The injected transport configuration, supplied at `allocate(config)` time. */
    private val config: TcpConfig,
    private val tlsContexts: LinuxTlsContexts,
) : TcpClientEngine,
    KernelAcks,
    SendProgress {
    constructor(config: TcpConfig = TcpConfig.Default) : this(config, LinuxTlsContexts.Process)

    /** What the TLS handshake settled; set by [open] when the config asks for TLS. */
    internal var handshake: Tls = Tls.None
        private set

    override val tls: Tls get() = handshake

    override val given: EngineGiven get() = EngineGiven.of(EnginePart.By(this), EnginePart.No, EnginePart.No)

    /** What the kernel's send queue shows (see [unackedBytes]): the count, or [ArrivalAtClose.Unseen] once the descriptor is closed. */
    override fun arrivalAtClose(): ArrivalAtClose = arrival()

    /** Bytes of a recv that completed for a reader cancelled before it resumed; the next read returns them. */
    private val salvage = RecvSalvage { readBufferSource.giveBack(it) }

    /** What the next read has room for: the configured read size while reads fit it, up to twice that when they fill it. */
    private val readSizing: AdaptiveReadSize by lazy { AdaptiveReadSize(config.io.readBufferSize) }

    /** Where a read takes its buffer: the injected factory, through its pool. */
    private val ownReads = lazy { ReadBufferSource(config) }
    private val readBufferSource: ReadBufferSource by ownReads

    private val descriptor = SocketDescriptor(teardown = { freeTls() })

    /**
     * Completed by [closeInternal]. Until the connect race hands a descriptor to [descriptor], the attempts
     * hold their own, which [SocketDescriptor.close] cannot reach; [open] watches this to end them.
     */
    private val closeRequested = CompletableDeferred<Unit>()
    private var tlsEnd: LinuxTlsEnd? = null
    private val ssl: CPointer<SSL>? get() = tlsEnd?.ssl

    /** What is known of the peer; read and written under [turn] once the connection is open. */
    private var peer: PeerProof = PeerProof.None

    /**
     * One OpenSSL call at a time, with the look at why it did not finish: the connection is one state, and a read and a
     * write in it at once report each other's outcome. Held for a call that never blocks, never for a wait on the socket.
     * The descriptor's last-out release frees the connection only when no read or write is inside, so it never meets a call.
     */
    private val turn = Mutex()

    /** Runs [block] with this socket's descriptor while it cannot be closed under it: for tests that read the descriptor's own state. */
    internal fun <T> withDescriptorNow(block: (fd: Int) -> T): T = descriptor.withOpenNow(block)

    /**
     * What the kernel's send queue holds that the peer has not acknowledged (`SIOCOUTQ`: unsent and sent-unacked), now; negative
     * when the descriptor is closed or unreadable. Under TLS these are the encrypted bytes.
     */
    override fun unackedBytes(): Long =
        try {
            withDescriptorNow { fd ->
                memScoped {
                    val queued = alloc<IntVar>()
                    if (ioctl(fd, SIOCOUTQ_REQUEST.convert(), queued.ptr) == 0) queued.value.toLong() else -1L
                }
            }
        } catch (_: Throwable) {
            -1L
        }

    override suspend fun sendProgress(): Long =
        try {
            withDescriptorNow(::bytesAcked)
        } catch (_: TransportException) {
            0L
        }

    override val isOpen: Boolean get() = descriptor.isOpen

    override val readPolicy: Deadline get() = config.readPolicy
    override val maxFrameBytes: ByteCount get() = config.maxFrameBytes

    override val writePolicy: Deadline get() = config.writePolicy

    override suspend fun localPort(): ConnectionPort = connectionPortOf(descriptor.withOpenNowOr(0, ::getLocalPort))

    override suspend fun remotePort(): ConnectionPort = connectionPortOf(descriptor.withOpenNowOr(0, ::getRemotePort))

    override suspend fun open(to: Dial) {
        val timeout = config.connectTimeout
        val tlsConfig = config.tls

        try {
            // One moment for the whole dial (connect, then TLS), fixed before either.
            val began = config.clocks.marks.markNow()
            val until = expiryAfter(timeout, config.clocks.marks)
            descriptor.adopt(asThisDeviceSays { connectUnlessClosed(to, timeout) })
            if (tlsConfig != null) {
                descriptor.withOpen { fd -> initTls(fd, to, tlsConfig, timeout, until, began) }
            }
            // Ended as the handshake was over: nothing is handed over as open that is not. The ring engine, no longer the default, only looks: a
            // TLS close that began still has the descriptor while its close_notify goes, so this look can miss it, and the caller then holds a
            // connection that ends at once. The epoll engine takes a step on its [SocketClaim] here, which a close cannot pass unseen.
            if (!descriptor.isOpen) throw closedWhileOpening(SocketOperation.Connect)
        } catch (e: Exception) {
            closeInternal()
            scopedSends.close()
            releaseBuffers()
            throw e
        }
    }

    /** The connect race, ended by [close] as well as by its own outcome ([raceUnlessClosed]). */
    private suspend fun connectUnlessClosed(
        to: Dial,
        timeout: Duration,
    ): Int =
        raceUnlessClosed(closeRequested, closeWon = { closeSocket(it) }) {
            connectRace(
                candidates = config.transport.endpointsOf(to),
                dialedOf = { Dialed.Endpoint(it, to) },
                pacing = config.connectPacing,
                verdict = AttemptVerdict::of,
                close = { closeSocket(it) },
            ) { candidate ->
                config.transport.admitWithin(candidate, to, DialTransport.Stream)
                connectCandidate(candidate, Dialed.Endpoint(candidate, to), timeout)
            }
        }

    /** One connect attempt to a resolved literal: the connected descriptor on success, closed again on failure. */
    private suspend fun connectCandidate(
        candidate: SocketAddress,
        dialed: Dialed,
        timeout: Duration,
    ): Int {
        val context = WhileDialing.To(dialed)
        return withAddressRecord(candidate, dialed) { entry ->
            val fd = dialSocket(entry.ai_family, config.options, NetworkBinding.DefaultRoute, context)
            try {
                connectWithIoUring(fd, entry.ai_addr!!, entry.ai_addrlen, timeout, context)
                refuseItself(fd, dialed)
                fd
            } catch (e: Throwable) {
                closeSocket(fd)
                throw e
            }
        }
    }

    private suspend fun connectWithIoUring(
        fd: Int,
        addr: CPointer<sockaddr>,
        addrLen: socklen_t,
        timeout: Duration,
        context: WhileDialing.To,
    ) {
        val until = expiryAfter(timeout, config.clocks.marks)
        var step = 0
        while (true) {
            val completion = submitOnRing(until) { sqe, _ -> io_uring_prep_connect(sqe, fd, addr, addrLen) }
            // Our deadline for the handshake; the kernel's ETIMEDOUT (SYN retransmissions ran out) is a result below.
            if (completion !is RingCompletion.Kernel) break
            // No memory for the SYN: the kernel put the socket back as it was, so the same connect is made again.
            if (!StreamAnswer.isShortage(completion.result)) return throwUnlessConnected(fd, completion.result, context)
            if (pauseOnRing(until, step++) == RingCompletion.DeadlineExpired) break
        }
        throw connectTimedOut(timeout, context.dialed)
    }

    private suspend fun initTls(
        fd: Int,
        to: Dial,
        tlsConfig: TlsConfig,
        timeout: Duration,
        until: Expiry,
        began: TimeMark,
    ) {
        val end = LinuxTlsEnd.Client.to(to, tlsConfig, tlsContexts)
        tlsEnd = end
        // Attach socket to SSL: its writes send with MSG_NOSIGNAL, so a reset peer is an error, not SIGPIPE.
        if (ssl_set_fd_nosignal(end.ssl, fd) != 1) throw TransportException(TlsFault.SetupFailed(TlsSetupStep.SocketAttach))

        // Perform non-blocking handshake using io_uring for polling
        performTlsHandshake(fd, to, end, timeout, until, began)
        handshake = end.settled()
        peer = end.proof
    }

    /**
     * Makes this socket the server end of an accepted connection on [fd]: adopts the descriptor and completes the TLS handshake
     * under [tls] within [timeout]. Anything thrown is the connection's refusal (a [TransportFailure.Tls]: the client's
     * certificate, no common protocol, the handshake); the socket is closed then.
     */
    internal suspend fun acceptTls(
        fd: Int,
        tls: LinuxServerTls,
        timeout: Duration,
        arrival: Arrival,
    ) {
        descriptor.adopt(fd)
        try {
            descriptor.withOpen { open -> serverHandshake(open, tls, timeout, arrival) }
        } catch (e: Throwable) {
            closeInternal()
            scopedSends.close()
            releaseBuffers()
            throw e
        }
    }

    private suspend fun serverHandshake(
        fd: Int,
        tls: LinuxServerTls,
        timeout: Duration,
        arrival: Arrival,
    ) {
        val end = LinuxTlsEnd.Server.of(tls, config.bufferFactory)
        tlsEnd = end
        val ssl = end.ssl
        if (ssl_set_fd_nosignal(ssl, fd) != 1) throw TransportException(TlsFault.SetupFailed(TlsSetupStep.SocketAttach))
        val marks = config.clocks.marks
        val witness = HandshakeWitness("server", marks.markNow(), timeout)
        val until = expiryAfter(timeout, marks)
        var turns = TlsTurns.Start
        while (true) {
            ssl_socket_moved_nothing()
            val result = SSL_accept(ssl)
            if (result == 1) break
            val moved = ssl_socket_moved() != 0
            // Before the client's hello nothing moves, and with it something does.
            if (moved) arrival.heard()
            turns = turns.again(moved)
            when (val error = SSL_get_error(ssl, result)) {
                SSL_ERROR_WANT_READ -> {
                    arrival.waits()
                    awaitHandshake(witness, fd, POLLIN, until, turns)
                    arrival.heard()
                }
                SSL_ERROR_WANT_WRITE -> awaitHandshake(witness, fd, POLLOUT, until, turns)
                else -> throw end.refusal(error)
            }
        }
        handshake = end.settled()
    }

    private suspend fun awaitHandshake(
        witness: HandshakeWitness,
        fd: Int,
        events: Int,
        until: Expiry,
        turns: TlsTurns,
    ) {
        if (until.hasPassed() || handshakeWait(witness, fd, events.toShort(), until, turns)) {
            throw TransportException(TlsFault.HandshakeFailed(PlatformDetail.Text(witness.report(ssl, fd))))
        }
    }

    /** One wait of a handshake, counted by [witness]: true when it timed out. A test's [HandshakeSeam] may answer it. */
    private suspend fun handshakeWait(
        witness: HandshakeWitness,
        fd: Int,
        events: Short,
        until: Expiry,
        turns: TlsTurns,
    ): Boolean {
        witness.waiting(events)
        val seam = HandshakeSeam.wait
        val expired =
            if (seam != null) {
                seam(fd, events, until)
            } else {
                waitForPoll(fd, SocketDescriptor.Lane.Read, events, until, turns) == Waited.TimedOut
            }
        witness.ended(expired)
        return expired
    }

    /**
     * Non-blocking TLS handshake using io_uring poll.
     * Loops on SSL_connect() handling WANT_READ/WANT_WRITE with io_uring polling.
     */
    private suspend fun performTlsHandshake(
        fd: Int,
        to: Dial,
        end: LinuxTlsEnd,
        timeout: Duration,
        until: Expiry,
        began: TimeMark,
    ) {
        val witness = HandshakeWitness("client", config.clocks.marks.markNow(), timeout)
        var turns = TlsTurns.Start

        while (true) {
            ssl_socket_moved_nothing()
            val result = SSL_connect(ssl)
            if (result == 1) {
                // Handshake complete
                return
            }

            val error = SSL_get_error(ssl, result)
            when (error) {
                SSL_ERROR_WANT_READ, SSL_ERROR_WANT_WRITE -> {
                    turns = turns.again(ssl_socket_moved() != 0)
                    val events = if (error == SSL_ERROR_WANT_READ) POLLIN else POLLOUT
                    if (until.hasPassed() || handshakeWait(witness, fd, events.toShort(), until, turns)) {
                        // The dial's budget ran out in the handshake: noted for the failure's evidence (FailureDetail).
                        witness.report(ssl, fd)
                        throw connectTimedOut(timeout, Dialed.Target(to))
                    }
                }
                SSL_ERROR_WANT_CERTIFICATE_VERIFY ->
                    when (val first = end.judge()) {
                        is ServerVerdict.Last -> Unit
                        is ServerVerdict.UpToTheApp ->
                            end.settle(
                                config.clocks.monotonic.within(
                                    timeout - began.elapsedNow(),
                                    { throw connectTimedOut(timeout, Dialed.Target(to)) },
                                ) { raceUnlessClosed(closeRequested, closeWon = { }) { first.ask() } },
                            )
                    }
                else -> throw end.refusal(error)
            }
        }
    }

    /** How a poll ended; one a close ended throws instead. */
    private enum class Waited { Ready, TimedOut }

    /**
     * Wait for socket to be ready for read or write using io_uring poll. A timeout is answered, not thrown: whether it is
     * a handshake, a read or a write that timed out is the caller's to say. A pause comes first when [turns] says one is due.
     */
    private suspend fun waitForPoll(
        fd: Int,
        lane: SocketDescriptor.Lane,
        events: Short,
        until: Expiry,
        turns: TlsTurns,
    ): Waited {
        val step = turns.pauseStep
        if (step != TlsTurns.NO_PAUSE && descriptor.pause(fd, lane, until, step) == RingCompletion.DeadlineExpired) return Waited.TimedOut
        val result =
            when (
                val completion =
                    descriptor.submit(fd, lane, until) { sqe, open ->
                        io_uring_prep_poll_add(sqe, open, events.toUInt())
                    }
            ) {
                is RingCompletion.Kernel -> completion.result
                RingCompletion.DeadlineExpired -> return Waited.TimedOut
            }

        if (result >= 0) {
            if (events.toInt() != POLLOUT || saysRoom(result)) return Waited.Ready
            // It told something else than room (POLLRDHUP): wait for room alone.
            return if (descriptor.awaitRoom(fd, lane, until) == RingCompletion.DeadlineExpired) Waited.TimedOut else Waited.Ready
        }
        val errorCode = -result
        // A close cancels a parked poll. A cancel on an open socket was meant for the operation before: the caller asks again.
        if (!descriptor.isOpen || errorCode == EBADF) throw TransportException(ClosedFault.Closed)
        if (endedByACancel(result)) return Waited.Ready
        return when (StreamAnswer.of(errorCode)) {
            is StreamAnswer.Again ->
                if (descriptor.pause(fd, lane, until, 0) == RingCompletion.DeadlineExpired) Waited.TimedOut else Waited.Ready
            is StreamAnswer.Ended -> throw mapErrnoToException(errorCode, "poll")
        }
    }

    private val chunks = OwnedChunks(::readForScopes, arrivals = true) { readBufferSource.giveBack(it) }
    private val linkReads =
        TcpReads(chunks, Leases, config.maxFrameBytes, config.clocks.monotonic, config.bufferFactory)
            .also { it.servedBy(IoUringManager.tells) }

    @InternalSocketApi
    override val scopedReads: ScopedReads get() = linkReads

    @InternalSocketApi
    override val scopedSends: ChunkedSends =
        ScopedSends(
            OrderedWrites(config.clocks.monotonic, ::writeWhole, ::gathered, ::packerNow, PortionSealing.By(::sealPortion)),
            linkReads,
            { config.sendBudget },
        ) { config.bufferFactory }

    /** Scoped reads' bytes: counted by the scoped reads themselves as they arrive. */
    private suspend fun readForScopes(deadline: Duration): Outcome<ReadBuffer, TransferFailed> = translateRead { readRaw(deadline) }

    internal suspend fun readRaw(deadline: Duration): ReadBuffer = descriptor.withOpen { fd -> readOpen(fd, deadline) }

    private suspend fun readOpen(
        fd: Int,
        deadline: Duration,
    ): ReadBuffer {
        (salvage.take() as? Salvaged.Held)?.let { return it.buffer }
        // Allocate buffer with native memory for zero-copy io_uring read
        // One read's size is IoTuning.readBufferSize, never SO_RCVBUF: a waiting read holds it.
        val readSize = readSizing.size
        val bufferSize = readSize.toIntClamped()
        val buffer = readBufferSource.acquire(readSize)

        try {
            // Receives into the buffer's own memory, so one without it (native, or an array that can be pinned) is refused:
            // a staged copy would take the bytes and drop them.
            if (buffer.nativeMemoryAccess == null && buffer.managedMemoryAccess == null) {
                throw TransportException(IoFault.BufferNotAddressable)
            }
            val bytesRead =
                buffer.withNativeAddress { address, _ ->
                    val ptr = address.toCPointer<ByteVar>()!!
                    if (ssl != null) {
                        // TLS read with polling for non-blocking socket
                        sslRead(fd, ptr, bufferSize, deadline)
                    } else {
                        // io_uring async read
                        readWithIoUring(fd, ptr, bufferSize, deadline, buffer)
                    }
                }

            // The peer's end ends reads only: this side may still write, until it closes.
            // Under TLS that is the peer's close_notify, which nothing else can look like.
            if (bytesRead == 0) throw if (ssl == null) streamEnd.read(fd) else TransportException(TransportFailure.Closed.EndOfStream)
            readSizing.observe(bytesRead)
            buffer.position(bytesRead)
            buffer.resetForRead()
            return buffer
        } catch (e: Throwable) {
            // However the read ends without bytes for the caller: cancelled, the peer's end (0 bytes), an error or a deadline. Safe to
            // free: submitAndWait ensures the kernel is done with the buffer. Unless the recv completed with bytes anyway: those are
            // out of the socket, so the next read returns them.
            if (!salvage.isHolding(buffer)) readBufferSource.giveBack(buffer)
            throw e
        }
    }

    /**
     * SSL read with io_uring polling for non-blocking sockets.
     * Handles WANT_READ/WANT_WRITE by polling until data is available. 0 is the peer's close_notify.
     */
    private suspend fun sslRead(
        fd: Int,
        ptr: CPointer<ByteVar>,
        size: Int,
        timeout: Duration,
    ): Int {
        val until = expiryAfter(timeout, config.clocks.marks)
        var turns = TlsTurns.Start

        while (true) {
            val events =
                turn.withLock {
                    ssl_socket_moved_nothing()
                    val result = SSL_read(ssl, ptr, size)
                    if (result > 0) {
                        peer = peer.opened()
                        return result
                    }
                    val failure = errno
                    turns = turns.again(ssl_socket_moved() != 0)
                    when (SSL_get_error(ssl, result)) {
                        SSL_ERROR_WANT_READ -> POLLIN.toShort()
                        SSL_ERROR_WANT_WRITE -> POLLOUT.toShort()
                        // The peer's close_notify ends reads only: this side may still write, until it closes.
                        SSL_ERROR_ZERO_RETURN -> return 0
                        // The socket itself: its end with no close_notify before it (a read of 0), or its error.
                        SSL_ERROR_SYSCALL ->
                            throw if (result ==
                                0
                            ) {
                                TransportException(TransportFailure.Closed.EndUnconfirmed)
                            } else {
                                mapErrnoToException(failure, "recv")
                            }
                        else -> throw TransportException(
                            openFault(TlsIoPhase.Read, peer),
                        )
                    }
                }
            if (until.hasPassed()) throw readTimeout(timeout)
            if (waitForPoll(fd, SocketDescriptor.Lane.Read, events, until, turns) == Waited.TimedOut) throw readTimeout(timeout)
        }
    }

    private val fairness = DirectReadFairness()

    /** Bytes already buffered come back on this thread; only an empty socket waits through io_uring. */
    private suspend fun readWithIoUring(
        fd: Int,
        ptr: CPointer<ByteVar>,
        size: Int,
        timeout: Duration,
        buffer: PlatformBuffer,
    ): Int {
        if (fairness.yieldDue()) yield()
        val now = recvNow(fd, ptr, size)
        if (now >= 0) return now
        when (val answer = StreamAnswer.of(-now)) {
            is StreamAnswer.Ended -> endedBy(answer)
            is StreamAnswer.Again -> Unit
        }
        fairness.waited()
        return waitForRecv(fd, ptr, size, timeout, buffer)
    }

    private suspend fun waitForRecv(
        fd: Int,
        ptr: CPointer<ByteVar>,
        size: Int,
        timeout: Duration,
        buffer: PlatformBuffer,
    ): Int {
        val until = expiryAfter(timeout, config.clocks.marks)
        return descriptor.receiveAgain(
            fd,
            until,
            // Our deadline, not the kernel's ETIMEDOUT (TCP giving up on the peer, which is an errno): the read's own timeout leaf.
            expired = { throw readTimeout(timeout) },
            ended = ::endedBy,
        ) {
            descriptor.submit(
                fd,
                SocketDescriptor.Lane.Read,
                until,
                abandoned = { received -> if (received > 0) salvage.hold(buffer, received) },
                // The ring's thread has the bytes: a receive parked for a small whole frame has it decoded here, before it is resumed.
                onCompleted = { received -> chunks.arrivedIn(buffer, received) },
            ) { sqe, open ->
                io_uring_prep_recv(sqe, open, ptr, size.convert(), 0)
            }
        }
    }

    private fun readTimeout(deadline: Duration) = TransportException(TransportFailure.Timeout.Read(deadline, LocalStall.Unsupported))

    /** The receive ended the reads: throws what [answer] means. */
    private fun endedBy(answer: StreamAnswer.Ended): Nothing {
        val failure = receiveFailure(answer)
        if (failure.failure is TransportFailure.Closed) closeInternal()
        throw failure
    }

    /** All of [buffer]; what is left in it was not taken in time. Throws how the link ended. */
    private suspend fun writeWhole(
        buffer: ReadBuffer,
        deadline: Duration,
    ) = if (ssl == null) {
        writePacked(buffer, deadline)
    } else {
        descriptor.withOpen { fd -> writeOpen(fd, buffer, deadline) }
    }

    /** The buffers go in one gather: one `sendmsg` with an iovec each, and a short send resumes at the exact byte. TLS seals them one by one, in one turn. */
    private suspend fun gathered(
        buffers: List<ReadBuffer>,
        deadline: Duration,
    ) {
        if (ssl != null) {
            packer.value.tally.split()
            descriptor.withOpen { fd -> sslWriteAll(fd, buffers, deadline) }
            return
        }
        if (!descriptor.isOpen) throw TransportException(ClosedFault.Closed)
        val written = packer.value.writeGroupWithin(buffers, deadline, config.clocks.monotonic)
        written.orPassed { throw passed(deadline, it) }.let { }
        buffers.movedPastWritten()
    }

    /** The writer for the queue's runs: the descriptor's while it is open, never under TLS (its writes wrap through SSL). */
    private fun packerNow(): PackingWriter? = if (ssl == null && descriptor.isOpen) packer.value else null

    /**
     * Plain writes on this socket: one goes out at once when the socket is free, and writes that arrive while one is
     * in flight leave together in one gathering `sendmsg` (opportunistic packing). Every byte of [buffer] is written.
     */
    private val packer: Lazy<PackingWriter> =
        lazy(LazyThreadSafetyMode.PUBLICATION) {
            val sink =
                IoUringGatherSink(
                    descriptor,
                    copies = config.bufferFactory,
                    ourDirection = ourDirection,
                    ends = streamEnd.told,
                    closeLink = ::cutLink,
                )
            PackingWriter(sink, WriteCounting.tally("linux-uring")) { cont, result -> cont.resumeWith(result) }.also { sink.writer = it }
        }

    /** The timeout of a write of which [left] bytes may be out: nothing can follow a part, so with one the link ends. */
    private fun passed(
        deadline: Duration,
        left: Int,
    ): TransportException {
        if (left > 0) cutLink()
        return TransportException(TransportFailure.Timeout.Write(deadline, LocalStall.Unsupported, left.toLong()))
    }

    private suspend fun writePacked(
        buffer: ReadBuffer,
        deadline: Duration,
    ) {
        if (!descriptor.isOpen) throw TransportException(ClosedFault.Closed)
        // An opt-in Bounded(d) write that blows its deadline is DESTRUCTIVE (RFC_WRITE_TIMEOUT_CONTRACT §4). A socket that
        // takes the bytes at once (the inline non-blocking send) answers with nothing armed.
        val written = packer.value.writeWithin(buffer, deadline, config.clocks.monotonic)
        val count = written.orPassed { throw passed(deadline, it) }
        // Moved by the caller that owns the buffer again, only once its bytes were sent.
        buffer.position(buffer.position() + count)
    }

    private suspend fun writeOpen(
        fd: Int,
        buffer: ReadBuffer,
        deadline: Duration,
    ) {
        if (buffer.remaining() == 0) return
        val until = expiryAfter(deadline, config.clocks.marks)
        takeTlsTurn(deadline)
        try {
            sslWriteInTurn(fd, buffer, deadline, until)
        } finally {
            tlsWrites.give()
        }
    }

    /** All of [buffers] as one message: the turn is held from the first to the last, and one that stops with a part out ends the link. */
    private suspend fun sslWriteAll(
        fd: Int,
        buffers: List<ReadBuffer>,
        deadline: Duration,
    ): Int {
        val until = expiryAfter(deadline, config.clocks.marks)
        takeTlsTurn(deadline)
        var sent = 0
        try {
            for (buffer in buffers) if (buffer.hasRemaining()) sent += sslWriteInTurn(fd, buffer, deadline, until)
            return sent
        } catch (e: Throwable) {
            if (sent > 0) cutLink()
            throw e.afterSending(sent.toLong())
        } finally {
            tlsWrites.give()
        }
    }

    /**
     * Under TLS, all of [portion] as one message; false, with none of it taken, without. Its owner may take the memory back while this waits:
     * only OpenSSL's own call reads it, in a step of the portion's. A call that has to be made again gets the same bytes, from a copy then
     * (`SSL_MODE_ACCEPT_MOVING_WRITE_BUFFER`).
     */
    private suspend fun sealPortion(portion: Portion): Boolean {
        val ssl = ssl ?: return false
        descriptor.withOpen { fd ->
            takeTlsTurn(Duration.INFINITE)
            var begun = false
            var turns = TlsTurns.Start
            try {
                ourDirection.refuseWrite()
                while (true) {
                    val answer =
                        turn.withLock {
                            if (!portion.begin()) return@withLock SEALED_ALL
                            try {
                                ssl_socket_moved_nothing()
                                val bytes = portion.current
                                val result =
                                    bytes.withNativeAddress { address, _ ->
                                        SSL_write(ssl, address.toCPointer<ByteVar>()!!, minOf(bytes.remaining(), RECORD))
                                    }
                                if (result > 0) {
                                    bytes.position(bytes.position() + result)
                                    return@withLock SEALED_SOME
                                }
                                val failure = errno
                                turns = turns.again(ssl_socket_moved() != 0)
                                waitsFor(SSL_get_error(ssl, result), failure)
                            } finally {
                                portion.rest()
                            }
                        }
                    if (answer == SEALED_ALL) return@withOpen
                    begun = true
                    if (answer == SEALED_SOME) {
                        turns = TlsTurns.Start
                        continue
                    }
                    waitForPoll(fd, SocketDescriptor.Lane.Write, answer.toShort(), Expiry.Never, turns).let { }
                }
            } catch (e: Throwable) {
                if (begun) cutLink()
                throw e
            } finally {
                tlsWrites.give()
            }
        }
        return true
    }

    /** What the socket must be for OpenSSL's call to be made again, or the throw it came to. */
    private fun waitsFor(
        error: Int,
        failure: Int,
    ): Int =
        when (error) {
            SSL_ERROR_WANT_READ -> POLLIN
            SSL_ERROR_WANT_WRITE -> POLLOUT
            // The socket itself: its error, as a write with no TLS tells it.
            SSL_ERROR_SYSCALL -> throw mapErrnoToException(failure, "send")
            else -> throw TransportException(openFault(TlsIoPhase.Write, peer))
        }

    /** Waits for the writes ahead no longer than [deadline]: past it nothing of this write went, and the link goes on. */
    private suspend fun takeTlsTurn(deadline: Duration) {
        if (!tlsWrites.tryTake() && tlsWrites.take(deadline, config.clocks.monotonic) == MessageTurn.PASSED) {
            throw writeTimeout(deadline, left = 0)
        }
    }

    /** All of [buffer], with the turn. */
    private suspend fun sslWriteInTurn(
        fd: Int,
        buffer: ReadBuffer,
        deadline: Duration,
        until: Expiry,
    ): Int {
        ourDirection.refuseWrite()
        // The readable window in native memory: zero-copy for native memory or a pinnable array, else a staged copy read
        // by index with the source unmoved, so a reader of it on another thread never sees a staged-but-unsent position;
        // its position is advanced once, by the bytes actually sent. The pin or the copy is held to
        // the end of the send, which waits the kernel out.
        return buffer.withNativeAddress { address, _ ->
            val ptr = address.toCPointer<ByteVar>()!!
            val bytesSent = sslWrite(fd, ptr, buffer.remaining(), deadline, until)
            buffer.position(buffer.position() + bytesSent)
            bytesSent
        }
    }

    /**
     * SSL write with io_uring polling for non-blocking sockets: every byte of [size], or a throw. OpenSSL keeps what it
     * could not hand the socket as a half-sent record that only a retry with these same bytes finishes, so a write that
     * ends (cancelled, timed out, failed) after OpenSSL asked to wait closes the link: no other write may follow it. Only with [tlsWrites].
     */
    private suspend fun sslWrite(
        fd: Int,
        ptr: CPointer<ByteVar>,
        size: Int,
        timeout: Duration,
        until: Expiry,
    ): Int {
        var recordHalfSent = false
        var turns = TlsTurns.Start
        try {
            while (true) {
                val events =
                    turn.withLock {
                        ssl_socket_moved_nothing()
                        val result = SSL_write(ssl, ptr, size)
                        if (result > 0) return result
                        val failure = errno
                        turns = turns.again(ssl_socket_moved() != 0)
                        waitsFor(SSL_get_error(ssl, result), failure).toShort()
                    }
                // How much of it OpenSSL handed the socket it does not say: a record is begun, so all of the write counts as out.
                recordHalfSent = true
                if (until.hasPassed()) throw writeTimeout(timeout, left = size)
                val waited = waitForPoll(fd, SocketDescriptor.Lane.Write, events, until, turns)
                if (waited == Waited.TimedOut) throw writeTimeout(timeout, left = size)
            }
        } catch (e: Throwable) {
            if (recordHalfSent) cutLink()
            throw e
        }
    }

    private fun writeTimeout(
        deadline: Duration,
        left: Int,
    ) = TransportException(TransportFailure.Timeout.Write(deadline, LocalStall.Unsupported, left.toLong()))

    /** One message at a time, from its first record to its last: another write, or our close_notify, waits until it is over. */
    private val tlsWrites = MessageTurn()

    /** How the peer's bytes ended, told by whichever of this socket's plain sends and receives learned it first. */
    private val streamEnd = LinuxStreamEnd()

    /** Whether this side ended its own direction ([closeWrite]). */
    private val ourDirection = OurDirection()

    /** Ends our direction after every byte written: close_notify first under TLS, then a FIN. Reads go on. */
    override suspend fun closeWrite(): Outcome<Unit, TransferFailed> =
        endingOurDirection(writesLeft = { packerNow()?.endWrites() }) {
            // A close that came while this waited ended the write it waited for: that is no end after every byte.
            if (!descriptor.isOpen) throw TransportException(ClosedFault.Closed)
            // The first call ends it; a second sends nothing (a second SSL_shutdown would wait for the peer's close_notify).
            ourDirection.endWith(abort = ::closeInternal) { begins ->
                descriptor.withOpen { fd ->
                    // Bounded like the goodbye: an alert the peer will not take is a write that timed out, and the link ends (endWith),
                    // never a FIN after half an alert that would read as a cut. The limit counts from its turn: a write before it has its own.
                    if (ssl != null) {
                        val limit = goodbyeLimit(writePolicy)
                        val sent =
                            tlsWrites.holding {
                                // A write ahead that did not go whole ended the link: that is no end after every byte.
                                if (!descriptor.isOpen) throw TransportException(ClosedFault.Closed)
                                begins()
                                sslSendCloseNotify(fd, expiryAfter(limit, config.clocks.marks))
                            }
                        if (sent == AlertOutcome.GaveUp) throw writeTimeout(limit, left = 0)
                    }
                    begins()
                    if (platform.posix.shutdown(fd, platform.posix.SHUT_WR) != 0) {
                        // Under TLS the close_notify that went is our end (RFC 8446 section 6.1). A peer that had closed already answers it
                        // with a reset, a round trip later: whether that was here before this call is no part of the answer.
                        if (ssl == null || errno != ENOTCONN) throwSocketException("shutdown")
                    }
                }
            }
        }

    /**
     * Sends close_notify, waiting for the socket to take it; the peer's own is not awaited (reads see it). Bounded by [until]
     * on the config's clock ([sendCloseNotifyWithin]), the wait for POLLOUT included.
     * [AlertOutcome.GaveUp] says the alert did not all go out; what that means is the caller's.
     */
    private suspend fun sslSendCloseNotify(
        fd: Int,
        until: Expiry,
    ): AlertOutcome {
        var turns = TlsTurns.Start
        return sendCloseNotifyWithin(
            step = {
                turn.withLock {
                    ssl_socket_moved_nothing()
                    val result = SSL_shutdown(ssl)
                    turns = turns.again(ssl_socket_moved() != 0)
                    if (result >= 0) {
                        ShutdownStep.Sent
                    } else {
                        when (SSL_get_error(ssl, result)) {
                            SSL_ERROR_WANT_WRITE -> ShutdownStep.WaitToWrite
                            SSL_ERROR_WANT_READ -> ShutdownStep.WaitToRead
                            else -> throw TransportException(
                                TlsFault.IoFailed(TlsIoPhase.Shutdown, PlatformDetail.Text(getOpenSSLError())),
                            )
                        }
                    }
                }
            },
            passed = until::hasPassed,
            wait = { step ->
                val events = if (step == ShutdownStep.WaitToWrite) POLLOUT else POLLIN
                waitForPoll(fd, SocketDescriptor.Lane.Goodbye, events.toShort(), until, turns) == Waited.TimedOut
            },
        )
    }

    /**
     * Refuses further reads and writes and cancels any parked one at once — closing the descriptor alone
     * does not wake a parked recv on Linux ARM64 (issue #83) — and ends a connect still in flight. The
     * descriptor, and the TLS state with it, goes when the last read or write still inside lets go of it.
     */
    private fun closeInternal() {
        descriptor.close()
        closeRequested.complete(Unit)
    }

    /** Set when [abort] asks for a reset: the TLS teardown then sends no close_notify. */
    @kotlin.concurrent.Volatile
    private var resetAsked = false

    /** Run by [descriptor] exactly once, while the descriptor is open and no read or write is using it. */
    private fun freeTls() {
        salvage.discard()
        tlsEnd?.let {
            // A reset says no close_notify: the alert would reach the peer ahead of the RST and read as a clean end.
            if (!resetAsked) SSL_shutdown(it.ssl)
            it.free()
            tlsEnd = null
        }
    }

    /** The end of this connection's memory: what its own read pool keeps goes back to the factory, and a buffer still out is freed when it comes back. */
    private fun releaseBuffers() {
        if (ownReads.isInitialized()) ownReads.value.close()
    }

    override suspend fun close() {
        descriptor.askClose()
        // What is queued leaves first, in the background (the caller's close returns at once); then the link closes.
        scopedSends.closeGracefully(scopedReads, writePolicy) { closeNow() }
    }

    /**
     * The goodbye: after everything written (and the TLS close_notify, sent as the descriptor is released) the FIN, then what the
     * peer still sends is read and dropped on the ring until its end or [goodbyeLimit] on the config's clock, and only then the
     * descriptor closes. A close with bytes the peer sent unread would otherwise reset the connection, and a reset lets the
     * peer's stack throw away what it has not read: our data and our close_notify. A message with a part out goes first, whole, or the
     * connection is reset ([finishWithin]); [abort] still resets.
     */
    private suspend fun closeNow() {
        scopedSends.close()
        // One moment for the whole goodbye, fixed here: the alert and the drain share what [goodbyeLimit] gives, so
        // the goodbye takes that limit once at the most, not twice. What the peer sent before that is dropped even when the alert took
        // it all ([dropWhatComes]): left unread, it would turn this close into a reset.
        val limit = goodbyeLimit(writePolicy)
        val until = expiryAfter(limit, config.clocks.marks)
        // Under TLS, our close_notify goes out as part of the goodbye, properly (every WANT_WRITE awaited), not the one SSL_shutdown
        // the descriptor's teardown makes as a fallback: a graceful close owes the peer the alert before the FIN. Skipped when our
        // direction already ended (closeWrite sent it). An alert that cannot be flushed is given up, not thrown: a close does not fail on it.
        try {
            if (packer.isInitialized()) packer.value.finishWithin(limit, config.clocks.monotonic, ::cutLink)
            // Behind the message under way, as any write: the alert after a part of it would tell the peer that the part is all.
            if (ssl != null && !resetAsked) {
                if (tlsWrites.take(limit, config.clocks.monotonic) == MessageTurn.PASSED) cutLink() else goodbyeInTurn(until)
            }
        } finally {
            // Whatever ended the alert, a cancellation included, the descriptor goes: a close finishes under a cancel.
            descriptor.closeGracefully(until)
            closeRequested.complete(Unit)
            releaseBuffers()
            // Told last: the end, then what the connection still holds once its pools gave their memory back.
            scopedReads.close()
            if (packer.isInitialized()) packer.value.close(TransportException(ClosedFault.Closed))
        }
    }

    /** close_notify at a close, with [tlsWrites]'s turn, which it gives back. */
    private suspend fun goodbyeInTurn(until: Expiry) {
        try {
            if (!resetAsked && ourDirection.end()) descriptor.withOpen { fd -> sslSendCloseNotify(fd, until) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // swallowed-cause-ok: an alert that could not be sent (a reset, a failed shutdown) leaves a close that still closes
            Unit
        } finally {
            tlsWrites.give()
        }
    }

    /** A write stopped with a part of its message out: the connection is reset, since a FIN would tell the peer that the part is all. */
    private fun cutLink() {
        resetAsked = true
        descriptor.abort()
        closeRequested.complete(Unit)
    }

    /** Resets the connection (see [TcpEngine.abort]): the descriptor lingers zero, then closes as [close] does. */
    override fun abort() {
        resetAsked = true
        scopedReads.askedClose(CloseWaits.Immediate)
        scopedSends.close()
        descriptor.abort()
        releaseBuffers()
        scopedReads.close()
        closeRequested.complete(Unit)
        if (packer.isInitialized()) packer.value.close(TransportException(ClosedFault.Closed))
    }

    /**
     * Test hook: user_data of the recv currently parked in io_uring, or 0 if no read is
     * in flight. Lets a deterministic test wait until a read is observably parked before
     * racing close() against it (issue #83) instead of guessing with a fixed delay.
     */
    internal fun parkedReadUserDataForTest(): Long = descriptor.inFlight(SocketDescriptor.Lane.Read)

    /** Test hook: user_data of the send parked in io_uring, or 0 once the kernel is done with every send's buffer. */
    internal fun parkedWriteUserDataForTest(): Long = descriptor.inFlight(SocketDescriptor.Lane.Write)
}

/** `SIOCOUTQ` of linux/sockios.h: bytes in the send queue not yet acknowledged. */
internal const val SIOCOUTQ_REQUEST = 0x5411

/** The most bytes one TLS record holds (RFC 8446 section 5.1). */
private const val RECORD = 16 * 1024

/** What a step of a sealed portion came to, beside the events a wait is for. */
private const val SEALED_ALL = 0
private const val SEALED_SOME = -1
