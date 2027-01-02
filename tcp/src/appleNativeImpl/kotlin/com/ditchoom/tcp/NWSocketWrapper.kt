@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Host
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.NSDataBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.ReadBuffer.Companion.EMPTY_BUFFER
import com.ditchoom.buffer.bytes
import com.ditchoom.io.ChunkedSends
import com.ditchoom.io.Deadline
import com.ditchoom.io.DescriptorTable
import com.ditchoom.io.LocalStall
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.chunk.Leases
import com.ditchoom.io.chunk.OwnedChunks
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.chunk.WriteCounting
import com.ditchoom.io.descriptorExhaustion
import com.ditchoom.outcome.CloseWriteFailed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.HalfCloseNotOnTheWire
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.sansio.CloseWaits
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.tcp.internal.seat.goodbyeLimit
import com.ditchoom.tcp.nwhelpers.SocketErrorTypeDns
import com.ditchoom.tcp.nwhelpers.SocketErrorTypePosix
import com.ditchoom.tcp.nwhelpers.SocketErrorTypeTls
import com.ditchoom.tcp.nwhelpers.nw_helper_local_port
import com.ditchoom.tcp.nwhelpers.nw_helper_remote_port
import com.ditchoom.tcp.nwhelpers.nw_helper_send_tcp_final
import com.ditchoom.tcp.nwhelpers.nw_helper_tcp_receive
import com.ditchoom.transport.ChainFault
import com.ditchoom.transport.ChainVerdict
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.Counted
import com.ditchoom.transport.GoodbyeOutcome
import com.ditchoom.transport.HeardAlert
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.NetworkAccess
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.PeerProof
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.PlatformVerifyError
import com.ditchoom.transport.PresentedChain
import com.ditchoom.transport.ResolveFailure
import com.ditchoom.transport.ScopedSends
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TlsAlert
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TlsIoPhase
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.TrustStoreUsed
import com.ditchoom.transport.askedClose
import com.ditchoom.transport.closeGracefully
import com.ditchoom.transport.fault
import com.ditchoom.transport.tls.Tls
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import platform.Network.nw_connection_t
import platform.posix.EACCES
import platform.posix.EADDRINUSE
import platform.posix.EADDRNOTAVAIL
import platform.posix.EAFNOSUPPORT
import platform.posix.EBADF
import platform.posix.ECONNABORTED
import platform.posix.ECONNREFUSED
import platform.posix.ECONNRESET
import platform.posix.EHOSTDOWN
import platform.posix.EHOSTUNREACH
import platform.posix.EINVAL
import platform.posix.EMFILE
import platform.posix.EMSGSIZE
import platform.posix.ENETDOWN
import platform.posix.ENETRESET
import platform.posix.ENETUNREACH
import platform.posix.ENFILE
import platform.posix.ENOBUFS
import platform.posix.ENOMEM
import platform.posix.ENOTCONN
import platform.posix.EPERM
import platform.posix.EPIPE
import platform.posix.ETIMEDOUT
import kotlin.concurrent.AtomicReference
import kotlin.concurrent.Volatile
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.ref.createCleaner
import kotlin.time.Duration

/**
 * Base socket wrapper using Apple's Network.framework with zero-copy buffer integration.
 *
 * Read operations return [ReadBuffer] backed by NSData without copying data.
 * Write operations pass NSData directly to Network.framework without copying.
 */
@OptIn(ExperimentalForeignApi::class)
internal open class NWSocketWrapper(
    /** Injected-once configuration, supplied at `allocate(config)` / accept time. */
    internal val config: TcpConfig = TcpConfig.Default,
) : TcpEngine,
    KernelAcks,
    LeavesAtClose {
    override val tls: Tls get() = Tls.None

    override val given: EngineGiven get() = EngineGiven.of(EnginePart.No, EnginePart.By(this), EnginePart.No)
    internal var connection: nw_connection_t = null
        private set

    /** What is known of the peer: nothing until a dial's handshake is done, then what it and the data say. */
    private val peer = AtomicReference<PeerProof>(PeerProof.None)

    /** A dial's handshake is done, and [proof] is what it says of the peer; before the connection is adopted. */
    internal fun shookHands(proof: PeerProof) {
        peer.value = proof
    }

    /** Whose a dialled connection is: a close or a reset ends it, whether the dial is still waiting or not. */
    internal val claim = SocketClaim<NwConnectionRelease>()

    /** Takes over [conn], released through [release], which the connection's state handler also reports its failure to. */
    internal fun adopt(
        conn: nw_connection_t,
        release: NwConnectionRelease,
    ) {
        connection = conn
        holding = Holding.Connection(release)
    }

    /** The connections of the connect under way, which a close or an abort during it cancels instead of leaving them to finish. */
    private val attempts = AtomicReference<List<Attempt>>(emptyList())

    /** One connect attempt: its connection, and what ends the wait for its answer. */
    internal class Attempt(
        val release: NwConnectionRelease,
        private val interrupt: () -> Unit,
    ) {
        fun end() {
            interrupt()
            release.abort()
        }
    }

    /** A connect attempt begins; one that began after this socket closed is ended at once. */
    internal fun attempting(attempt: Attempt) {
        while (true) {
            val current = attempts.value
            if (attempts.compareAndSet(current, current + attempt)) break
        }
        // The close sets its flag before it reads the list, and this adds before it reads the flag: one of them sees the other.
        if (closedLocally) attempt.end()
    }

    internal fun attempted(attempt: Attempt) {
        while (true) {
            val current = attempts.value
            if (attempts.compareAndSet(current, current - attempt)) return
        }
    }

    private fun abortAttempts() {
        attempts.value.forEach { it.end() }
    }

    /** What [connection] is released through: by [closeInternal], or by the collector once this socket is unreachable. */
    @Volatile
    private var holding: Holding = Holding.Unset

    /** Hands the open connection's release to [use]: it outlives this socket's close, and tells of what that left to the background. */
    internal fun withRelease(use: (NwConnectionRelease) -> Unit) =
        when (val held = holding) {
            is Holding.Connection -> use(held.release)
            Holding.Unset -> Unit
        }

    private sealed interface Holding {
        data object Unset : Holding

        @OptIn(ExperimentalNativeApi::class)
        class Connection(
            val release: NwConnectionRelease,
        ) : Holding {
            /** Runs [NwConnectionRelease.abandon] when the owning socket is collected without having been closed. */
            private val cleaner = createCleaner(release) { it.abandon() }
        }
    }

    private val readMutex = Mutex()

    /** What the next `nw_connection_receive` may take: the configured read size while arrivals fit it, up to twice that when they fill it. */
    private val readSizing = AdaptiveReadSize(config.io.readBufferSize)

    /**
     * The single outstanding native receive, if one is in flight — enforces single-flight (RFC §3.2).
     * Network.framework has no per-receive cancel, so a `nw_connection_receive` can't be abandoned;
     * instead the one-shot completion is captured here and, on a caller timeout, left outstanding for
     * the next `read()` to re-await. Non-destructive: a deadline does not tear down the connection.
     */
    @Volatile
    private var inFlightRead: CompletableDeferred<ReadBuffer>? = null

    @Volatile
    internal var closedLocally = false

    @Volatile
    internal var connectionReady = false

    /** What ended the connection when a receive answered an error before this side closed it; null otherwise. */
    @Volatile
    private var endedByError: TransportException? = null

    /** What a call on the closed socket answers: a connection a receive saw fail ended with that failure (a reset), not with a close of ours. */
    private fun whyClosed(): TransportException = endedByError ?: TransportException(ClosedFault.Closed)

    override val readPolicy: Deadline get() = config.readPolicy
    override val maxFrameBytes: ByteCount get() = config.maxFrameBytes
    override val writePolicy: Deadline get() = config.writePolicy

    override val isOpen: Boolean get() = !closedLocally && connectionReady

    override suspend fun localPort(): ConnectionPort =
        connection?.let { connectionPortOf(nw_helper_local_port(it).toInt()) } ?: ConnectionPort.Unknown

    override suspend fun remotePort(): ConnectionPort =
        connection?.let { connectionPortOf(nw_helper_remote_port(it).toInt()) } ?: ConnectionPort.Unknown

    private val chunks = OwnedChunks(::readForScopes, arrivals = true)
    private val linkReads =
        TcpReads(chunks, Leases, config.maxFrameBytes, config.clocks.monotonic, config.bufferFactory).also {
            it.limitUnavailable(NoLimitReason.NetworkFramework)
        }

    @InternalSocketApi
    override val scopedReads: ScopedReads get() = linkReads

    @InternalSocketApi
    override val scopedSends: ChunkedSends =
        ScopedSends(
            OrderedWrites(config.clocks.monotonic, ::writeWhole, ::gathered, ::packerNow),
            linkReads,
            { config.sendBudget },
        ) { config.bufferFactory }

    /** Scoped reads' bytes: counted by the scoped reads themselves as they arrive. */
    private suspend fun readForScopes(deadline: Duration): Outcome<ReadBuffer, TransferFailed> = translateRead { readRaw(deadline) }

    /**
     * Zero-copy read operation (RFC §3.2 orphaned-read single-flight). Returns a buffer backed by
     * NSData received from Network.framework, enforcing [deadline] **non-destructively**:
     *
     *  - **Enforced (Axis 1):** the caller waits at most [deadline] for the receive; on expiry it
     *    fails with [TransportFailure.Timeout.Read] rather than blocking forever.
     *  - **Non-destructive (Axis 2):** a timeout abandons only the *wait*. The native receive stays
     *    outstanding (Network.framework has no per-receive cancel) and its result is left in
     *    [inFlightRead] for the next `read()` to re-await — no data is lost and the connection is not
     *    cancelled. `closeInternal()` runs only on a genuine EOF / error / [close], never on a timeout.
     *  - **Buffer safety (§3.2):** the NSData buffer is materialized only when the receive callback
     *    fires, so a gave-up caller can never free a buffer a live receive is still filling.
     */
    private suspend fun readRaw(deadline: Duration): ReadBuffer {
        if (closedLocally) throw whyClosed()
        val conn = connection ?: throw TransportException(ClosedFault.Closed)
        // A send that failed after its write returned: this read is where the caller learns of it.
        val sendFailure = packerCell.value?.sink?.failure()
        if (sendFailure != null) throw sendFailure
        return readMutex.withLock {
            val pending = inFlightRead ?: startReceive(conn).also { inFlightRead = it }
            // The close sets its flag before it ends the read in flight, and this stores the read before it looks at the flag: one of them sees the other.
            if (closedLocally) pending.completeExceptionally(TransportException(ClosedFault.Closed))
            val waited =
                try {
                    if (deadline.isInfinite()) {
                        WithinDeadline.Completed(pending.await())
                    } else {
                        pending.awaitWithin(deadline, AppleDeadlineTimer)
                    }
                } catch (e: Throwable) {
                    // Only a receive that itself failed or hit EOF (its deferred completed exceptionally)
                    // ends single-flight: the next read() starts a fresh receive. A waiter cancelled from
                    // outside (Job.cancel, a race loser, scope shutdown) abandons only its wait, exactly
                    // like the deadline branch above: the receive is still outstanding in Network.framework
                    // and its bytes belong to the connection, so the next read() re-awaits it. Forgetting
                    // it here would post a second receive and the first one's bytes would be completed into
                    // a deferred nobody awaits.
                    if (pending.isCancelled) inFlightRead = null
                    throw e
                }
            when (waited) {
                is WithinDeadline.Completed -> {
                    inFlightRead = null
                    waited.value
                }
                // Deadline elapsed: leave the native receive outstanding (single-flight) and abandon only
                // the wait — the next read() re-awaits this same receive. Do NOT cancel the connection
                // (RFC §3.2, Axis 2).
                WithinDeadline.Expired -> throw TransportException(TransportFailure.Timeout.Read(deadline, LocalStall.Unsupported))
            }
        }
    }

    /**
     * Schedules the one-shot native receive that backs [readRaw] and captures its completion in a
     * [CompletableDeferred]. Runs no timeout of its own — enforcement is the caller's `withTimeout`
     * — so the receive stays outstanding across a caller timeout (RFC §3.2) and completes when the
     * peer finally sends, the stream ends, the connection errors, or [close] cancels it.
     */
    private fun startReceive(conn: nw_connection_t): CompletableDeferred<ReadBuffer> {
        val deferred = CompletableDeferred<ReadBuffer>()
        nw_helper_tcp_receive(conn, 1u, readSizing.size.toIntClamped().toUInt()) { data, isComplete, errorDomain, errorCode, errorDesc ->
            // The peer's end or an error also ends a close's drain, which may have no receive of its own left to see it.
            if (errorDomain != 0 || isComplete?.boolValue == true) (holding as? Holding.Connection)?.release?.peerEnded()
            when {
                // After this side's close the bytes are the drain's, not a reader's: they are dropped, not queued for a read that is over.
                data != null && data.length.toInt() > 0 && !closedLocally -> {
                    peer.value = peer.value.opened()
                    readSizing.observe(data.length.toInt())
                    // Zero-copy: wrap NSData directly using NSDataBuffer. NW can hand over the last
                    // bytes together with the error that ended the connection (a RST behind data); the
                    // bytes come first, and the next receive reports the error again on its own.
                    val buffer = NSDataBuffer(data, ByteOrder.BIG_ENDIAN)
                    buffer.position(data.length.toInt())
                    buffer.resetForRead()
                    // Network.framework's queue has the bytes: a receive parked for a small whole frame has it decoded here, before it is resumed.
                    chunks.arrived(buffer)
                    deferred.complete(buffer)
                }
                // This side's close ended the receive: NW completes a pending receive on cancel with
                // no data and no error, or with ECANCELED on force-cancel. Neither is the peer's EOF.
                closedLocally ->
                    deferred.completeExceptionally(
                        TransportException(ClosedFault.ClosedDuring(SocketOperation.Read)),
                    )
                // The error before `is_complete`: NW reports a peer's RST as is_complete together with
                // ECONNRESET, and reading `is_complete` first turned the reset into a clean EOF.
                errorDomain != 0 -> {
                    val failure =
                        mapSocketException(errorDomain, errorDesc, WhileDialing.Not(SocketOperation.Read), errorCode, peer = peer.value)
                    // Kept before the close, whoever waited for this receive: a read cancelled meanwhile never sees it, and a later write, read or
                    // closeWrite must not answer that this side closed.
                    endedByError = failure
                    closeInternal()
                    deferred.completeExceptionally(failure)
                }
                // The peer's end ends reads only: this side may still write, until it closes.
                isComplete?.boolValue == true -> deferred.completeExceptionally(TransportException(TransportFailure.Closed.EndOfStream))
                else -> {
                    deferred.complete(EMPTY_BUFFER)
                }
            }
        }
        return deferred
    }

    /** The writer for the queue's runs: the connection's, once it is ready and while this side has not closed it. */
    private fun packerNow(): PackingWriter? {
        if (closedLocally || !connectionReady || ourDirection.isEnded()) return null
        return connection?.let(::packerFor)
    }

    /**
     * Every write on this connection: one goes out at once when the connection is free, and writes that arrive while
     * one is in flight leave together, copied into one block and sent with one `nw_connection_send` (opportunistic
     * packing). Built on the first write, once the connection exists.
     */
    private fun packerFor(conn: nw_connection_t): PackingWriter {
        packerCell.value?.let { return it.writer }
        val nw = NwGatherSink(conn, peer)
        val sink = EarlySendSink(nw).also { nw.sink = it }
        val made =
            Sending(
                PackingWriter(sink, WriteCounting.tally("apple-nw")) { cont, result -> cont.resumeWith(result) }.also {
                    sink.writer =
                        it
                },
                sink,
            )
        if (!packerCell.compareAndSet(null, made)) return packerCell.value!!.writer
        failsWithConnection(sink::linkFailed)
        return made.writer
    }

    /** [NwConnectionRelease.failsWithIt] of this connection. */
    private fun failsWithConnection(end: (Throwable) -> Unit) {
        when (val held = holding) {
            is Holding.Connection -> held.release.failsWithIt(end)
            Holding.Unset -> Unit
        }
    }

    /** The writer of this connection and the sink that records a send which failed after its write returned. */
    private class Sending(
        val writer: PackingWriter,
        val sink: EarlySendSink,
    )

    private val packerCell = AtomicReference<Sending?>(null)

    /** Whether this side ended its own direction ([closeWrite]): a write after it is refused. */
    private val ourDirection = OurDirection()

    /**
     * What Network.framework still holds of the bytes we handed it: sends it took and has not completed. The bytes it already passed
     * to the socket are not visible from here, so this is a floor on what the peer has not acknowledged, never a guess above it.
     */
    override fun unackedBytes(): Long {
        val held = packerCell.value?.sink?.bytesInPlatform ?: 0L
        // Under TLS the records of sends already answered may still be inside Network.framework, which does not say how many are.
        return if (held == 0L && underTls && tlsEnd.value !is TlsEnd.Over) -1L else held
    }

    /**
     * What Network.framework still holds of the bytes handed to it (see [unackedBytes]): [ArrivalAtClose.Missing] when it holds some, else
     * [ArrivalAtClose.Unseen], NEVER [ArrivalAtClose.All]. Network.framework shows no acknowledgement counter: a count of zero only says it passed every
     * byte to the socket, whose send buffer (a peer that does not read keeps it full) is not visible from here, so zero is no proof that the peer's system
     * has them. This connection therefore never says Confirmed; Linux, which reads the kernel's own unacknowledged count, may.
     */
    override fun arrivalAtClose(): ArrivalAtClose {
        val held = unackedBytes()
        return if (held > 0L) ArrivalAtClose.Missing(Counted.Known(held.bytes)) else ArrivalAtClose.Unseen
    }

    /** Whether this connection's bytes go through TLS. Asked of the connection: an accepted one's config has no client TLS. */
    private val underTls: Boolean get() = tls != Tls.None

    /** How this side's graceful end went. */
    private sealed interface TlsEnd {
        data object NotYet : TlsEnd

        class Over(
            val outcome: GoodbyeOutcome,
        ) : TlsEnd
    }

    private val tlsEnd = AtomicReference<TlsEnd>(TlsEnd.NotYet)

    override fun leftAtClose(): AtClose =
        when (val end = tlsEnd.value) {
            TlsEnd.NotYet -> AtClose.Nothing
            is TlsEnd.Over ->
                when (end.outcome) {
                    GoodbyeOutcome.Sent, GoodbyeOutcome.AlreadySent, GoodbyeOutcome.Aborted -> AtClose.Nothing
                    GoodbyeOutcome.LimitReached -> AtClose.Cut(UnfinishedWhy.LimitReached)
                    GoodbyeOutcome.PeerGone -> AtClose.Cut(UnfinishedWhy.PeerGone(End.Lost(LossKind.Other)))
                    GoodbyeOutcome.Cut -> AtClose.Cut(UnfinishedWhy.Cut)
                }
        }

    /**
     * Writes [buffer]'s remaining bytes and advances its position past them, matching the JVM NIO contract. The
     * bytes are copied when the gather that carries them starts, so a cancelled caller's buffer is never read after
     * it gets the buffer back, and the connection stays open.
     */
    private suspend fun writeWhole(
        buffer: ReadBuffer,
        deadline: Duration,
    ) {
        if (closedLocally) throw whyClosed()
        ourDirection.refuseWrite()
        val conn = connection ?: throw TransportException(ClosedFault.Closed)
        val packer = packerFor(conn)
        // The default Deadline.UntilClosed passes an infinite deadline: suspend on back-pressure
        // (RFC_WRITE_TIMEOUT_CONTRACT §1). An opt-in Bounded(d) write that blows its own deadline is DESTRUCTIVE
        // (RFC §4): Network.framework has no per-send cancel, so cancel the connection. A caller's enclosing timeout
        // is a cancellation from outside and, like any other, leaves the connection open.
        // An opt-in Bounded(d) write that blows its own deadline is DESTRUCTIVE (RFC §4): Network.framework has no
        // per-send cancel, so cancel the connection. A caller's enclosing timeout is a cancellation from outside and,
        // like any other, leaves the connection open. A link that is free takes the bytes with nothing armed: the write
        // is over once nw_connection_send has taken its copy (EarlySendSink).
        val written = packer.writeWithin(buffer, deadline, config.clocks.monotonic)
        val count = written.orPassed { throw passed(deadline, it) }
        // Moved here, by the caller that owns the buffer again, only once its bytes were sent.
        buffer.position(buffer.position() + count)
    }

    /** The timeout of a write of which [left] bytes may be out: nothing can follow a part, so with one the link ends. */
    private fun passed(
        deadline: Duration,
        left: Int,
    ): TransportException {
        if (left > 0) abort()
        return TransportException(TransportFailure.Timeout.Write(deadline, LocalStall.Unsupported, left.toLong()))
    }

    /**
     * Writes [buffers] as one gather: ONE `nw_connection_send` (the platform's copy of all of them, as for several writes
     * that queued together), every buffer moved past its bytes once they are sent.
     */
    private suspend fun gathered(
        buffers: List<ReadBuffer>,
        deadline: Duration,
    ) {
        if (closedLocally) throw whyClosed()
        ourDirection.refuseWrite()
        val conn = connection ?: throw TransportException(ClosedFault.Closed)
        val written = packerFor(conn).writeGroupWithin(buffers, deadline, config.clocks.monotonic)
        written.orPassed { throw passed(deadline, it) }.let { }
        buffers.movedPastWritten()
    }

    /**
     * Ends our direction with the final send (a FIN) after every earlier one; reads go on.
     *
     * Not under TLS, where it answers [HalfCloseNotOnTheWire]: Network.framework completes the final send
     * without error but puts nothing on the wire, neither close_notify nor a FIN; the FIN goes only when the socket
     * closes. Reads go on and deliver whatever the peer sends, but a peer that waits for our end never gets it.
     * Measured on macOS 27.2.1 (26B131, Xcode 27.2) with a standalone C client and a byte-logging proxy, TLS 1.2 and
     * 1.3, for the shared final context, a custom `is_final` context, the final context carrying data, and the default
     * stream context; plain TCP sends its FIN in every case. The header documents a "write close" for all of them.
     */
    override suspend fun closeWrite(): Outcome<Unit, CloseWriteFailed> {
        if (underTls) return Outcome.failed(HalfCloseNotOnTheWire)
        return endingOurDirection(writesLeft = { packerNow()?.endWrites() }) {
            if (closedLocally) throw whyClosed()
            val conn = connection ?: throw TransportException(ClosedFault.Closed)
            // The first call sends the final context; a second sends nothing.
            if (ourDirection.end()) {
                val sent = CompletableDeferred<Unit>()
                failsWithConnection { sent.completeExceptionally(it) }
                nw_helper_send_tcp_final(conn) { domain, code, description ->
                    if (domain ==
                        0
                    ) {
                        sent.complete(Unit)
                    } else {
                        sent.completeExceptionally(
                            mapSocketException(domain, description, WhileDialing.Not(SocketOperation.Shutdown), code, peer = peer.value),
                        )
                    }
                }
                sent.await()
            }
        }
    }

    internal fun closeInternal() {
        claim.end()
        if (closedLocally) return
        closedLocally = true
        connectionReady = false
        abortAttempts()
        when (val held = holding) {
            is Holding.Connection -> held.release.cancel()
            Holding.Unset -> Unit
        }
    }

    /**
     * Returns at once; what is still in flight drains in the background. The socket is closed from here on (reads and writes
     * fail as closed), the writer takes no more bytes, and the connection is cancelled by the first of: every send in flight
     * (and the final context sent after them, on plain TCP) answered, the write policy's deadline, or
     * [STALLED_CLOSE_LIMIT] without any answer when the policy has none, or
     * the connection entering `failed` ([NwConnectionRelease.failed]), which does not always answer the sends in flight. Under TLS the
     * answers are not enough, and the records behind them are waited for too ([NwWire.sendNothing]). A cancel drops the sends Network.framework has not written to the
     * socket, and a write that returned owes its bytes to the peer, so the connection is not cancelled before they are.
     * On plain TCP the drain holds the connection's release and the send sink, nothing of the caller or of this socket; under TLS it
     * holds this socket until the records are out, to tell its owner and its observer how the close went.
     */
    override suspend fun close() {
        // What is queued leaves first, in the background (the caller's close returns at once); then the link closes.
        scopedSends.closeGracefully(scopedReads, writePolicy) { closeNow() }
    }

    private suspend fun closeNow() {
        claim.end()
        val sending = packerCell.value
        val held = holding
        if (held !is Holding.Connection || closedLocally) {
            scopedReads.close()
            scopedSends.close()
            closeInternal()
            sending?.writer?.close(TransportException(ClosedFault.Closed))
            return
        }
        // The link is not over yet, so the reads' end is not told here: [goodbyeEnded] is the one place that tells it, once what was written has left
        // Network.framework (under TLS, its records) or was cut. Before that the system's own answers to the sends are still on their way, and
        // what it holds of them says nothing missing.
        scopedSends.close()
        closedLocally = true
        connectionReady = false
        // The connection stays up for the goodbye, so nothing cancels the receive a parked read waits on: this side's close ends it.
        inFlightRead?.completeExceptionally(TransportException(ClosedFault.ClosedDuring(SocketOperation.Read)))
        held.release.closeGracefully(
            owed = sending?.sink?.allSent(TransportException(ClosedFault.Closed), held.release::progressed),
            goodbye =
                Goodbye(
                    sendFinal = !underTls,
                    limit = goodbyeLimit(writePolicy),
                    clock = config.clocks.monotonic,
                    owedBound = owedBoundOf(writePolicy),
                    told = ::goodbyeEnded,
                ),
        )
    }

    /** The close is over (every send answered, or cut): how it went is told (under TLS, where the observer sees a goodbye), then the link's end. */
    private fun goodbyeEnded(outcome: GoodbyeOutcome) {
        tlsEnd.value = TlsEnd.Over(outcome)
        if (underTls) linkReads.goodbye(outcome)
        linkReads.close()
    }

    /**
     * Resets the connection now: `nw_connection_force_cancel` on the connection's queue, which drops what is unsent and ends
     * a drain that [close] left running (it cancels through the same release). The writer fails what is parked on it.
     */
    override fun abort() {
        claim.end()
        scopedReads.askedClose(CloseWaits.Immediate)
        scopedReads.close()
        scopedSends.close()
        closedLocally = true
        connectionReady = false
        val closed = TransportException(ClosedFault.Closed)
        // Before the connection's own failure for the cancel: what is parked on a send fails as closed.
        packerCell.value?.let {
            it.sink.end(closed)
            it.writer.close(closed)
        }
        abortAttempts()
        when (val held = holding) {
            is Holding.Connection -> held.release.abort()
            Holding.Unset -> Unit
        }
    }

    companion object {
        fun mapSocketException(
            errorDomain: Int,
            errorString: String?,
            context: WhileDialing,
            errorCode: Int = 0,
            /** What this connection's own chain check said, if it ran. */
            check: ChainCheck = ChainCheck.NotRun,
            /** What is known of the peer of an open connection. */
            peer: PeerProof = PeerProof.None,
        ): TransportException {
            val message = errorString ?: "Socket error"
            // Our own word on the server ended the handshake, however Network.framework then says that it ended.
            if (context is WhileDialing.To && check is ChainCheck.Refusal) {
                return TransportException(check.failure(context.dialed.dial.identity.certificateHost, message))
            }
            // The code decides, never the words of the text: the shim writes "POSIX error %d: strerror", "DNS error %d" and
            // "TLS error %d" (NWHelpers.def), and Darwin's strerror texts name none of the words a text match would look for.
            return when (errorDomain) {
                SocketErrorTypeDns -> unknownHostOf(context, message, errorDomain, errorCode)
                SocketErrorTypeTls -> {
                    val phase = context.tlsPhase
                    val said = PlatformDetail.Text(message)
                    TransportException(
                        appleHeardAlert(errorCode, phase).fault(phase, peer) {
                            // Network.framework's word for its chain check, though none of ours refused: no verdict.
                            if (errorCode in SEC_TRUST_REFUSALS) TlsFault.HandshakeFailed(said) else TlsFault.Platform(said)
                        },
                    )
                }
                SocketErrorTypePosix -> mapPosixError(errorCode, message, context)
                else -> TransportException(context.unmapped(PlatformCode.Nw(errorDomain, errorCode), PlatformDetail.Text(message)))
            }
        }

        /** A POSIX failure by its Darwin errno. A code with no row here is [IoFault.Unmapped], the errno kept raw. */
        private fun mapPosixError(
            errorCode: Int,
            message: String,
            context: WhileDialing,
        ): TransportException =
            when {
                // X4 (tcp_timer.c:1119-1120,1451,1837, tcp_subr.c:1471-1474 @ xnu-12377.121.6): on an established link, the retransmit, persist or keep timer dropped it.
                errorCode == ETIMEDOUT && context is WhileDialing.Not ->
                    TransportException(TransportFailure.Closed.LinkLost(LossKind.PeerUnanswered, PlatformDetail.Text(message)))
                // X4 at connect (the same timer, connection establishment): the system gave up, not our deadline.
                errorCode == ETIMEDOUT && context is WhileDialing.To ->
                    TransportException(TransportFailure.Connect.OsTimedOut(context.dialed, PlatformDetail.Text(message)))
                // X5 (tcp_subr.c:2104-2115,1471 @ xnu-12377.121.6): the ICMP errno kept as the soft error when that timer dropped an established link.
                (errorCode == ENETUNREACH || errorCode == EHOSTUNREACH || errorCode == EHOSTDOWN) && context is WhileDialing.Not ->
                    TransportException(TransportFailure.Closed.LinkLost(LossKind.PeerUnanswered, PlatformDetail.Text(message)))
                // ENETDOWN: this device's own network is down, which no timer had to find out.
                errorCode == ENETDOWN && context is WhileDialing.Not ->
                    TransportException(TransportFailure.Closed.LinkLost(LossKind.NetworkGone, PlatformDetail.Text(message)))
                // A firewall or a policy of this system, as Linux says it at a connect.
                (errorCode == EACCES || errorCode == EPERM) && context is WhileDialing.To ->
                    TransportException(
                        TransportFailure.Connect.AccessDenied(context.dialed, NetworkAccess.SystemPolicy, PlatformDetail.Text(message)),
                    )
                // X12 (uipc_socket.c:7504,7594-7597 @ xnu-12377.121.6): `sodefunct` leaves EBADF in `so_error`; its other codes (EPIPE, ENOTCONN) are not told from a close.
                errorCode == EBADF && context is WhileDialing.Not ->
                    TransportException(TransportFailure.Closed.LinkLost(LossKind.DestroyedByOs, PlatformDetail.Text(message)))
                // X12 at connect (uipc_socket.c:7504,7594-7597 @ xnu-12377.121.6): the same defunct socket's EBADF, reported while the connect was still being made.
                errorCode == EBADF && context is WhileDialing.To ->
                    TransportException(
                        TransportFailure.Connect.LinkLost(context.dialed, LossKind.DestroyedByOs, PlatformDetail.Text(message)),
                    )
                // X9 (in_pcb.c:995-1001,1012-1013,1047,1075,1100,847,912,978 @ xnu-12377.121.6): at a bind, the reserved port, the port in use, the address not local.
                context is WhileDialing.Binding -> mapBindError(errorCode, message, context)
                // X9 at connect (in_pcb.c:1176-1184,1240-1246): the ephemeral range is used up.
                errorCode == EADDRNOTAVAIL && context is WhileDialing.To ->
                    TransportException(TransportFailure.Connect.NoLocalPort(context.dialed, PlatformDetail.Text(message)))
                else -> mapPlainPosixError(errorCode, message, context)
            }

        private fun mapBindError(
            errorCode: Int,
            message: String,
            context: WhileDialing.Binding,
        ): TransportException {
            val detail = PlatformDetail.Text(message)
            return when (errorCode) {
                EADDRINUSE -> TransportException(TransportFailure.Listen.AddressInUse(context.port, detail))
                EADDRNOTAVAIL -> TransportException(TransportFailure.Listen.AddressNotLocal(detail))
                EACCES -> TransportException(TransportFailure.Listen.PermissionDenied(context.port, detail))
                else -> mapPlainPosixError(errorCode, message, context)
            }
        }

        private fun mapPlainPosixError(
            errorCode: Int,
            message: String,
            context: WhileDialing,
        ): TransportException {
            val detail = PlatformDetail.Text(message)
            val code = PlatformCode.Errno(errorCode)
            return when (errorCode) {
                ECONNRESET, ECONNABORTED, ENETRESET -> TransportException(TransportFailure.Closed.ConnectionReset(detail))
                EPIPE, ENOTCONN -> TransportException(TransportFailure.Closed.BrokenPipe(detail))
                EMFILE, ENFILE -> {
                    val exhaustion = descriptorExhaustion(if (errorCode == ENFILE) DescriptorTable.System else DescriptorTable.Process)
                    reasonFailure(context, TransportFailure.Resource.DescriptorsExhausted(exhaustion, detail)) {
                        TransportException(TransportFailure.Connect.DescriptorsExhausted(it, exhaustion, detail))
                    }
                }
                // ENOMEM, and ENOBUFS (X10), the same shortage of the kernel's: a typed connect failure while dialing.
                ENOMEM, ENOBUFS ->
                    reasonFailure(context, TransportFailure.Resource.OutOfMemory(detail)) {
                        TransportException(TransportFailure.Connect.OutOfMemory(it, detail))
                    }
                // X1 (tcp_input.c:4192,4521-4524, tcp_subr.c:228-229,2737-2740 @ xnu-12377.121.6): SYN_SENT only, so on any other call an op ran before the connect finished.
                ECONNREFUSED ->
                    connectFailure(context, { context.rejected(code, detail) }) {
                        TransportException(TransportFailure.Connect.Refused(it, detail))
                    }
                // Airplane mode is taken to say ENETDOWN: a route is there, and its interface is down.
                ENETUNREACH, ENETDOWN ->
                    connectFailure(context, { context.unmapped(code, detail) }) {
                        TransportException(TransportFailure.Connect.NetworkUnreachable(it, detail))
                    }
                // Darwin's EHOSTUNREACH reads "No route to host", and EHOSTDOWN "Host is down".
                EHOSTUNREACH, EHOSTDOWN ->
                    connectFailure(context, { context.unmapped(code, detail) }) {
                        TransportException(TransportFailure.Connect.HostUnreachable(it, detail))
                    }
                // A15, A16 (bind(2), connect(2), send(2) man pages): EACCES is a broadcast without SO_BROADCAST, the rest are arguments or states of our own call.
                EINVAL ->
                    TransportException(
                        if (context.isToThisHostItself()) {
                            TransportFailure.Connect.Refused(context.dialed, detail)
                        } else {
                            context.rejected(code, detail)
                        },
                    )
                EACCES, EPERM, EAFNOSUPPORT, EBADF, EMSGSIZE -> TransportException(context.rejected(code, detail))
                // ETIME (101, a STREAM ioctl timeout), EPROTO, ESHUTDOWN, EAGAIN, EINTR and every other errno: kept raw.
                else -> TransportException(context.unmapped(code, detail))
            }
        }

        /** The failure of a name that has no address: a name answers it; a literal has no lookup to fail. */
        private fun unknownHostOf(
            context: WhileDialing,
            message: String,
            domain: Int,
            code: Int,
        ): TransportException {
            val nw = PlatformCode.Nw(domain, code)
            val detail = PlatformDetail.Text(message)
            return when (context) {
                is WhileDialing.To ->
                    when (val target = context.dialed.dial.identity) {
                        is Host.Name ->
                            TransportException(
                                TransportFailure.UnknownHost.ResolveFailed(target, ResolveFailure.Os(code)),
                                TransportException(IoFault.Unmapped(SocketOperation.Connect, nw, detail)),
                            )
                        is Host.Literal -> TransportException(TransportFailure.Connect.Unclassified(context.dialed, detail))
                    }
                is WhileDialing.Binding, is WhileDialing.Not -> TransportException(context.unmapped(nw, detail))
            }
        }
    }
}

/** What a connection's own check of its server said: evidence of this connection, unlike the status its handshake ends with. */
internal sealed interface ChainCheck {
    /** No check ran: none was asked for, a session was resumed, or the handshake ended before the certificate came. */
    data object NotRun : ChainCheck

    data object Trusted : ChainCheck

    /** The server was refused, and the handshake ended by that. */
    sealed interface Refusal : ChainCheck {
        /** The refusal of the server dialled as [serverName], for which Network.framework said [message]. */
        fun failure(
            serverName: String,
            message: String,
        ): TransportFailure.Tls
    }

    /** Security.framework refused the chain with [status], against the roots of [trustStore]. */
    class Refused(
        val status: Int,
        val trustStore: TrustStoreUsed,
    ) : Refusal {
        override fun failure(
            serverName: String,
            message: String,
        ): TransportFailure.Tls =
            TransportFailure.Tls.ServerCertificateRejected(
                PeerCertificateRejection.ChainNotVerified(
                    serverName = serverName,
                    verdict = ChainVerdict(chainFaultOf(status), PlatformVerifyError.SecTrust(status, message)),
                    trustStore = trustStore,
                    chain = PresentedChain.NotReported,
                ),
            )
    }

    /** A pin, a hash or a verifier of the app refused the server: [why]. */
    class RefusedFor(
        val why: TransportFailure.Tls,
    ) : Refusal {
        override fun failure(
            serverName: String,
            message: String,
        ): TransportFailure.Tls = why
    }
}

/**
 * The `errSSL*` statuses (SecBase.h) Network.framework fails a handshake with when Security.framework's trust
 * evaluation refused the peer's chain. NW reports most refusals, an untrusted root included, as `errSSLBadCert`. The verdict
 * comes from the connection's own check ([ChainCheck]).
 */
internal val SEC_TRUST_REFUSALS =
    setOf(
        ERR_SSL_BAD_CERT,
        ERR_SSL_X_CERT_CHAIN_INVALID,
        ERR_SSL_UNKNOWN_ROOT_CERT,
        ERR_SSL_NO_ROOT_CERT,
        ERR_SSL_CERT_EXPIRED,
        ERR_SSL_CERT_NOT_YET_VALID,
        ERR_SSL_HOST_NAME_MISMATCH,
    )

internal fun chainFaultOf(status: Int): ChainFault =
    when (status) {
        ERR_SSL_X_CERT_CHAIN_INVALID, ERR_SSL_UNKNOWN_ROOT_CERT, ERR_SSL_NO_ROOT_CERT, ERR_SEC_NOT_TRUSTED, ERR_SEC_CREATE_CHAIN_FAILED ->
            ChainFault.UntrustedIssuer
        ERR_SSL_CERT_EXPIRED, ERR_SEC_CERTIFICATE_EXPIRED -> ChainFault.Expired
        ERR_SSL_CERT_NOT_YET_VALID, ERR_SEC_CERTIFICATE_NOT_VALID_YET -> ChainFault.NotYetValid
        ERR_SSL_HOST_NAME_MISMATCH, ERR_SEC_HOST_NAME_MISMATCH -> ChainFault.NameMismatch
        else -> ChainFault.Other
    }

/**
 * The alert the peer sent in [phase], from the `errSSLPeer*` statuses of SecBase.h (the ones Security.framework raises for an alert it
 * received: -9819 to -9840 in the order of the RFC's alert numbers). Three of the statuses do not mean what their names say, as every
 * alert sent for real shows (AppleTlsAlertFoldingTests): `errSSLPeerBadCert` comes for `certificate_unknown`, `errSSLPeerCertUnknown` for
 * `certificate_required`, and `errSSLBadCert`, the word for our own chain check, for `bad_certificate`. Such a status is told as the alerts
 * it may stand for; the last only on an open connection, where no check of ours can be meant. The reserved `no_certificate` (41) and
 * `bad_certificate_hash_value` (114), which no peer of TLS 1.2 or 1.3 has a reason to send, come under them too. A status that names no
 * peer alert is [HeardAlert.NotTold]: never a guess.
 */
internal fun appleHeardAlert(
    status: Int,
    phase: TlsIoPhase,
): HeardAlert =
    when {
        status == ERR_SSL_PEER_BAD_CERT -> HeardAlert.OneOf(listOf(TlsAlert.BadCertificate, TlsAlert(46)))
        status == ERR_SSL_PEER_CERT_UNKNOWN -> HeardAlert.OneOf(listOf(TlsAlert(46), TlsAlert.CertificateRequired))
        status == ERR_SSL_BAD_CERT && phase != TlsIoPhase.Handshake -> HeardAlert.OneOf(listOf(TlsAlert.BadCertificate))
        else -> peerAlertStatuses[status]?.let { HeardAlert.numbered(it) } ?: HeardAlert.NotTold
    }

private const val ERR_SSL_PEER_BAD_CERT = -9825
private const val ERR_SSL_PEER_CERT_UNKNOWN = -9829

private val peerAlertStatuses =
    mapOf(
        -9819 to 10, // errSSLPeerUnexpectedMsg
        -9820 to 20, // errSSLPeerBadRecordMac
        -9821 to 21, // errSSLPeerDecryptionFail
        -9822 to 22, // errSSLPeerRecordOverflow
        -9823 to 30, // errSSLPeerDecompressFail
        -9824 to 40, // errSSLPeerHandshakeFail
        -9826 to 43, // errSSLPeerUnsupportedCert
        -9827 to 44, // errSSLPeerCertRevoked
        -9828 to 45, // errSSLPeerCertExpired
        -9831 to 48, // errSSLPeerUnknownCA
        -9832 to 49, // errSSLPeerAccessDenied
        -9833 to 50, // errSSLPeerDecodeError
        -9834 to 51, // errSSLPeerDecryptError
        -9835 to 60, // errSSLPeerExportRestriction
        -9836 to 70, // errSSLPeerProtocolVersion
        -9837 to 71, // errSSLPeerInsufficientSecurity
        -9838 to 80, // errSSLPeerInternalError
        -9839 to 90, // errSSLPeerUserCancelled
        -9840 to 100, // errSSLPeerNoRenegotiation
    )

// What SecTrustEvaluateWithError refuses a chain with (SecBase.h).
private const val ERR_SEC_CREATE_CHAIN_FAILED = -25318
private const val ERR_SEC_HOST_NAME_MISMATCH = -67602
private const val ERR_SEC_CERTIFICATE_EXPIRED = -67818
private const val ERR_SEC_CERTIFICATE_NOT_VALID_YET = -67819
private const val ERR_SEC_NOT_TRUSTED = -67843
private const val ERR_SSL_X_CERT_CHAIN_INVALID = -9807
private const val ERR_SSL_BAD_CERT = -9808
private const val ERR_SSL_UNKNOWN_ROOT_CERT = -9812
private const val ERR_SSL_NO_ROOT_CERT = -9813
private const val ERR_SSL_CERT_EXPIRED = -9814
private const val ERR_SSL_CERT_NOT_YET_VALID = -9815
private const val ERR_SSL_HOST_NAME_MISMATCH = -9843
