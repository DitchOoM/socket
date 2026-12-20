@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Host
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.NSDataBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.ReadBuffer.Companion.EMPTY_BUFFER
import com.ditchoom.io.BytesWritten
import com.ditchoom.io.Deadline
import com.ditchoom.io.DescriptorTable
import com.ditchoom.io.LocalStall
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.ScopedSends
import com.ditchoom.io.WriteResult
import com.ditchoom.io.chunk.Leases
import com.ditchoom.io.chunk.OwnedChunks
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.chunk.WriteCounting
import com.ditchoom.io.descriptorExhaustion
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.CloseWaits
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
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.PlatformVerifyError
import com.ditchoom.transport.PresentedChain
import com.ditchoom.transport.ResolveFailure
import com.ditchoom.transport.ScopedSends
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.TrustStoreUsed
import com.ditchoom.transport.askedClose
import com.ditchoom.transport.closeGracefully
import com.ditchoom.transport.tls.Tls
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import platform.Network.nw_connection_t
import platform.posix.ECONNABORTED
import platform.posix.ECONNRESET
import platform.posix.EMFILE
import platform.posix.ENFILE
import platform.posix.EPIPE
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
@OptIn(ExperimentalForeignApi::class, InternalSocketApi::class)
internal open class NWSocketWrapper(
    /** Injected-once configuration, supplied at `allocate(config)` / accept time. */
    internal val config: TcpConfig = TcpConfig.Default,
) : TcpConnection,
    KernelAcks {
    override val tls: Tls get() = Tls.None
    internal var connection: nw_connection_t = null
        private set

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

    override val readPolicy: Deadline get() = config.readPolicy
    override val maxFrameBytes: ByteCount get() = config.maxFrameBytes
    override val writePolicy: Deadline get() = config.writePolicy

    override val isOpen: Boolean get() = !closedLocally && connectionReady

    override suspend fun localPort(): Int =
        connection?.let {
            nw_helper_local_port(it).toInt()
        } ?: -1

    override suspend fun remotePort(): Int =
        connection?.let {
            nw_helper_remote_port(it).toInt()
        } ?: -1

    private val chunks = OwnedChunks(::readForScopes, arrivals = true)
    private val linkReads =
        TcpReads(chunks, Leases, config.maxFrameBytes, config.clocks.monotonic, config.bufferFactory).also {
            it.limitUnavailable(NoLimitReason.NetworkFramework)
        }

    @InternalSocketApi
    override val scopedReads: ScopedReads get() = linkReads

    @InternalSocketApi
    override val scopedSends: ScopedSends =
        ScopedSends(
            OrderedWrites(::writeAvailable, ::writeGathered, ::packerNow),
            linkReads,
            { config.sendBudget },
        ) { config.bufferFactory }

    /** Scoped reads' bytes: counted by the scoped reads themselves as they arrive. */
    private suspend fun readForScopes(deadline: Duration): Outcome<ReadBuffer> = translateRead { readRaw(deadline) }

    /**
     * Zero-copy read operation (RFC §3.2 orphaned-read single-flight). Returns a buffer backed by
     * NSData received from Network.framework, enforcing [deadline] **non-destructively**:
     *
     *  - **Enforced (Axis 1):** the caller waits at most [deadline] for the receive; on expiry it
     *    throws [SocketTimeoutException] rather than blocking forever.
     *  - **Non-destructive (Axis 2):** a timeout abandons only the *wait*. The native receive stays
     *    outstanding (Network.framework has no per-receive cancel) and its result is left in
     *    [inFlightRead] for the next `read()` to re-await — no data is lost and the connection is not
     *    cancelled. `closeInternal()` runs only on a genuine EOF / error / [close], never on a timeout.
     *  - **Buffer safety (§3.2):** the NSData buffer is materialized only when the receive callback
     *    fires, so a gave-up caller can never free a buffer a live receive is still filling.
     */
    private suspend fun readRaw(deadline: Duration): ReadBuffer {
        if (closedLocally) throw TransportException(ClosedFault.Closed)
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
                    closeInternal()
                    deferred.completeExceptionally(mapSocketException(errorDomain, errorDesc, errorCode = errorCode))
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

    /** The writer for runs of codec writes: the connection's, once it is ready and while this side has not closed it. */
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
        val nw = NwGatherSink(conn)
        val sink = EarlySendSink(nw).also { nw.sink = it }
        val made =
            Sending(
                PackingWriter(sink, WriteCounting.tally("apple-nw")) { cont, result -> cont.resumeWith(result) }.also {
                    sink.writer =
                        it
                },
                sink,
            )
        return if (packerCell.compareAndSet(null, made)) made.writer else packerCell.value!!.writer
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
    override fun unackedBytes(): Long = packerCell.value?.sink?.bytesInPlatform ?: 0L

    /**
     * Writes [buffer]'s remaining bytes and advances its position past them, matching the JVM NIO contract. The
     * bytes are copied when the gather that carries them starts, so a cancelled caller's buffer is never read after
     * it gets the buffer back, and the connection stays open.
     */
    override suspend fun writeAvailable(
        buffer: ReadBuffer,
        deadline: Duration,
    ): WriteResult {
        if (closedLocally) throw TransportException(ClosedFault.Closed)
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
        val written = packer.writeWithin(buffer, deadline)
        if (written < 0) {
            // Nothing of the write left (WRITE_EXPIRED_UNSENT): the link goes on; else part may be out and it ends.
            if (written == WRITE_EXPIRED) closeInternal()
            throw TransportException(TransportFailure.Timeout.Write(deadline, LocalStall.Unsupported))
        }
        // Moved here, by the caller that owns the buffer again, only once its bytes were sent.
        buffer.position(buffer.position() + written)
        return WriteResult.Wrote.of(written, buffer.remaining())
    }

    /**
     * Writes [buffers] as one gather: ONE `nw_connection_send` (the platform's copy of all of them, as for several writes
     * that queued together), every buffer moved past its bytes once they are sent.
     */
    override suspend fun writeGathered(
        buffers: List<ReadBuffer>,
        deadline: Duration,
    ): Outcome<BytesWritten> {
        if (buffers.size < 2) return super.writeGathered(buffers, deadline)
        if (closedLocally) throw TransportException(ClosedFault.Closed)
        ourDirection.refuseWrite()
        val conn = connection ?: throw TransportException(ClosedFault.Closed)
        val written = packerFor(conn).writeGroupWithin(buffers, deadline)
        if (written < 0) {
            // Nothing of the write left (WRITE_EXPIRED_UNSENT): the link goes on; else part may be out and it ends.
            if (written == WRITE_EXPIRED) closeInternal()
            throw TransportException(TransportFailure.Timeout.Write(deadline, LocalStall.Unsupported))
        }
        buffers.movedPastWritten()
        return Outcome.ok(BytesWritten(written))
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
    override suspend fun closeWrite(): Outcome<Unit> {
        if (config.tls != null) return Outcome.failed(HalfCloseNotOnTheWire)
        return endingOurDirection {
            if (closedLocally) throw TransportException(ClosedFault.Closed)
            val conn = connection ?: throw TransportException(ClosedFault.Closed)
            // The first call sends the final context; a second sends nothing.
            if (ourDirection.end()) {
                val sent = CompletableDeferred<Unit>()
                nw_helper_send_tcp_final(conn) { domain, code, description ->
                    if (domain ==
                        0
                    ) {
                        sent.complete(Unit)
                    } else {
                        sent.completeExceptionally(mapSocketException(domain, description, errorCode = code))
                    }
                }
                sent.await()
            }
        }
    }

    internal fun closeInternal() {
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
     * (and the final context sent after them, on plain TCP) answered, the write policy's deadline (a bounded policy only), or
     * the connection entering `failed` ([NwConnectionRelease.failed]), which does not always answer the sends in flight. A cancel drops the sends Network.framework has not written to the
     * socket, and a write that returned owes its bytes to the peer, so the connection is not cancelled before they are.
     * The drain holds the connection's release and the send sink, nothing of the caller or of this socket.
     */
    override suspend fun close() {
        // Codec writes still owed leave first, in the background (the caller's close returns at once); then the link closes.
        scopedSends.closeGracefully(scopedReads, writePolicy) { closeNow() }
    }

    private suspend fun closeNow() {
        scopedReads.close()
        scopedSends.close()
        val sending = packerCell.value
        val held = holding
        if (held !is Holding.Connection || closedLocally) {
            closeInternal()
            sending?.writer?.close(TransportException(ClosedFault.Closed))
            return
        }
        closedLocally = true
        connectionReady = false
        // The connection stays up for the goodbye, so nothing cancels the receive a parked read waits on: this side's close ends it.
        inFlightRead?.completeExceptionally(TransportException(ClosedFault.ClosedDuring(SocketOperation.Read)))
        sending?.writer?.close(TransportException(ClosedFault.Closed))
        held.release.closeGracefully(
            owed = sending?.sink?.whenSent(),
            goodbye =
                Goodbye(
                    sendFinal = config.tls == null,
                    limit = goodbyeLimit(writePolicy),
                    clock = config.clocks.monotonic,
                    owedBound = writePolicy.toDuration(),
                ),
        )
    }

    /**
     * Resets the connection now: `nw_connection_force_cancel` on the connection's queue, which drops what is unsent and ends
     * a drain that [close] left running (it cancels through the same release). The writer fails what is parked on it.
     */
    override fun abort() {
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
        @OptIn(InternalSocketApi::class)
        fun mapSocketException(
            errorDomain: Int,
            errorString: String?,
            context: WhileDialing = WhileDialing.Not,
            errorCode: Int = 0,
        ): TransportException {
            val message = errorString ?: "Socket error"
            val msgLower = message.lowercase()
            // The errno decides when NW gave one; the message text is the fallback below.
            if (errorDomain == SocketErrorTypePosix) {
                when (errorCode) {
                    ECONNRESET, ECONNABORTED -> return TransportException(
                        TransportFailure.Closed.ConnectionReset(PlatformDetail.Text(message)),
                    )
                    EPIPE -> return TransportException(TransportFailure.Closed.BrokenPipe(PlatformDetail.Text(message)))
                    EMFILE, ENFILE -> {
                        val exhaustion = descriptorExhaustion(if (errorCode == ENFILE) DescriptorTable.System else DescriptorTable.Process)
                        val detail = PlatformDetail.Text(message)
                        return reasonFailure(context, TransportFailure.Resource.DescriptorsExhausted(exhaustion, detail)) {
                            TransportException(TransportFailure.Connect.DescriptorsExhausted(it, exhaustion, detail))
                        }
                    }
                }
            }
            return when (errorDomain) {
                SocketErrorTypeDns -> unknownHostOf(context, message, ResolveFailure.Os(errorCode))
                SocketErrorTypeTls -> {
                    when {
                        context is WhileDialing.To && errorCode in SEC_TRUST_REFUSALS ->
                            TransportException(
                                TransportFailure.Tls.ServerCertificateRejected(
                                    PeerCertificateRejection.ChainNotVerified(
                                        serverName = context.dialed.dial.identity.certificateHost,
                                        verdict = ChainVerdict(chainFaultOf(errorCode), PlatformVerifyError.SecTrust(errorCode, message)),
                                        trustStore = TrustStoreUsed.SystemAnchors,
                                        chain = PresentedChain.NotReported,
                                    ),
                                ),
                            )
                        // A certificate rejection is a distinct typed reason from a generic handshake
                        // failure — pick TlsBadCertificate when the NW/Sec error names a cert.
                        msgLower.contains("certificate") ||
                            msgLower.contains("cert") ||
                            msgLower.contains("trust") ->
                            TransportException(TlsFault.CertificateInvalid(PlatformDetail.Text(message)))
                        msgLower.contains("handshake") ->
                            TransportException(TlsFault.HandshakeFailed(PlatformDetail.Text(message)))
                        else -> TransportException(TlsFault.Platform(PlatformDetail.Text(message)))
                    }
                }
                SocketErrorTypePosix -> {
                    when {
                        // DNS failures can arrive as POSIX errors on macOS
                        // (e.g., EAI_NONAME = "nodename nor servname provided")
                        msgLower.contains("nodename") ||
                            msgLower.contains("servname") ||
                            msgLower.contains("name or service not known") ||
                            msgLower.contains("host not found") ->
                            unknownHostOf(context, message, ResolveFailure.NotFound)
                        // ENOMEM during establishment — a typed connect failure.
                        msgLower.contains("cannot allocate memory") || msgLower.contains("out of memory") ->
                            reasonFailure(
                                context,
                                TransportFailure.Resource.OutOfMemory(PlatformDetail.Text(message)),
                            ) {
                                TransportException(
                                    TransportFailure.Connect.OutOfMemory(it, PlatformDetail.Text(message)),
                                )
                            }
                        msgLower.contains("connection refused") || msgLower.contains("econnrefused") ->
                            connectFailure(
                                context,
                                PlatformDetail.Text(message),
                            ) {
                                TransportException(
                                    TransportFailure.Connect.Refused(it, PlatformDetail.of(message)),
                                )
                            }
                        msgLower.contains("timed out") || msgLower.contains("timeout") ->
                            TransportException(
                                TransportFailure.Timeout.Platform(PlatformDetail.Text(message), LocalStall.Unsupported),
                            )
                        msgLower.contains("reset") || msgLower.contains("connection abort") ->
                            TransportException(
                                TransportFailure.Closed.ConnectionReset(PlatformDetail.Text(message)),
                            )
                        msgLower.contains("broken pipe") ->
                            TransportException(
                                TransportFailure.Closed.BrokenPipe(PlatformDetail.Text(message)),
                            )
                        msgLower.contains("not connected") || msgLower.contains("socket is not connected") ->
                            TransportException(
                                TransportFailure.Closed.BrokenPipe(PlatformDetail.Text(message)),
                            )
                        msgLower.contains("network") && msgLower.contains("unreachable") ->
                            connectFailure(
                                context,
                                PlatformDetail.Text(message),
                            ) {
                                TransportException(
                                    TransportFailure.Connect.NetworkUnreachable(it, PlatformDetail.Text(message)),
                                )
                            }
                        msgLower.contains("host") && msgLower.contains("unreachable") ->
                            connectFailure(
                                context,
                                PlatformDetail.Text(message),
                            ) {
                                TransportException(
                                    TransportFailure.Connect.HostUnreachable(it, PlatformDetail.Text(message)),
                                )
                            }
                        msgLower.contains("unreachable") ->
                            connectFailure(
                                context,
                                PlatformDetail.Text(message),
                            ) {
                                TransportException(
                                    TransportFailure.Connect.NetworkUnreachable(it, PlatformDetail.Text(message)),
                                )
                            }
                        else -> TransportException(IoFault.Platform(PlatformDetail.Text(message)))
                    }
                }
                else -> TransportException(IoFault.Platform(PlatformDetail.Text(message)))
            }
        }

        /** The failure of a name that has no address: a name answers it; a literal has no lookup to fail. */
        private fun unknownHostOf(
            context: WhileDialing,
            message: String,
            why: ResolveFailure,
        ): TransportException =
            when (context) {
                is WhileDialing.To ->
                    when (val target = context.dialed.dial.identity) {
                        is Host.Name ->
                            TransportException(
                                TransportFailure.UnknownHost.ResolveFailed(target, why),
                                TransportException(IoFault.Platform(PlatformDetail.Text(message))),
                            )
                        is Host.Literal ->
                            TransportException(TransportFailure.Connect.Unclassified(context.dialed, PlatformDetail.Text(message)))
                    }
                WhileDialing.Not -> TransportException(IoFault.Platform(PlatformDetail.Text(message)))
            }
    }
}

/**
 * The `errSSL*` statuses (SecBase.h) Network.framework fails a handshake with when Security.framework's trust
 * evaluation refused the server's chain. NW reports most refusals, an untrusted root included, as `errSSLBadCert`.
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
        ERR_SSL_X_CERT_CHAIN_INVALID, ERR_SSL_UNKNOWN_ROOT_CERT, ERR_SSL_NO_ROOT_CERT -> ChainFault.UntrustedIssuer
        ERR_SSL_CERT_EXPIRED -> ChainFault.Expired
        ERR_SSL_CERT_NOT_YET_VALID -> ChainFault.NotYetValid
        ERR_SSL_HOST_NAME_MISMATCH -> ChainFault.NameMismatch
        else -> ChainFault.Other
    }

private const val ERR_SSL_X_CERT_CHAIN_INVALID = -9807
private const val ERR_SSL_BAD_CERT = -9808
private const val ERR_SSL_UNKNOWN_ROOT_CERT = -9812
private const val ERR_SSL_NO_ROOT_CERT = -9813
private const val ERR_SSL_CERT_EXPIRED = -9814
private const val ERR_SSL_CERT_NOT_YET_VALID = -9815
private const val ERR_SSL_HOST_NAME_MISMATCH = -9843
