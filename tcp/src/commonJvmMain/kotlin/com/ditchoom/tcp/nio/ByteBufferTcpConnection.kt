@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp.nio

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.Deadline
import com.ditchoom.io.LinkLoss
import com.ditchoom.io.LocalStall
import com.ditchoom.io.chunk.StagedPieces
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.sansio.CloseWaits
import com.ditchoom.sansio.after
import com.ditchoom.tcp.BytesWritten
import com.ditchoom.tcp.CiphertextRoom
import com.ditchoom.tcp.CloseNotifyEnd
import com.ditchoom.tcp.ConnectionPort
import com.ditchoom.tcp.JvmTlsHandler
import com.ditchoom.tcp.KernelBuffer
import com.ditchoom.tcp.OurDirection
import com.ditchoom.tcp.ReadBufferSource
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpOption
import com.ditchoom.tcp.TcpOptions
import com.ditchoom.tcp.TcpReads
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.TlsSide
import com.ditchoom.tcp.afterSending
import com.ditchoom.tcp.connectionPortOf
import com.ditchoom.tcp.endingOurDirection
import com.ditchoom.tcp.internal.nio.util.aClose
import com.ditchoom.tcp.internal.nio.util.localAddressOrNull
import com.ditchoom.tcp.internal.nio.util.shutdownOutputNow
import com.ditchoom.tcp.internal.seat.goodbyeLimit
import com.ditchoom.tcp.internal.seat.sharedPartialRecords
import com.ditchoom.tcp.internal.seat.sharedSeatReads
import com.ditchoom.tcp.offTheAndroidMainThread
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.GoodbyeOutcome
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TlsIoPhase
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.askedClose
import com.ditchoom.transport.tls.Tls
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.StandardSocketOptions
import java.nio.channels.NetworkChannel
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration

@OptIn(InternalSocketApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class, com.ditchoom.io.InternalIoApi::class)
internal abstract class ByteBufferTcpConnection<T : NetworkChannel>(
    /** The injected-once configuration tree, supplied at `allocate(config)` / accept time. */
    protected val config: TcpConfig = TcpConfig.Default,
) : TcpConnection {
    protected lateinit var socket: T
    internal var tlsHandler: JvmTlsHandler? = null

    override val tls: Tls get() = tlsHandler?.settled ?: Tls.None

    /**
     * The single per-connection source of receive buffers — a pool over [config]'s buffer factory, so
     * `readRaw` reuses buffers instead of allocating a fresh GC-reclaimed one per read (see
     * [ReadBufferSource]).
     */
    private val ownReads = lazy { ReadBufferSource(config) }
    protected val readBufferSource: ReadBufferSource by ownReads

    /**
     * Where TLS puts what it opens for a scoped read: with the default factory the process's shared read pool, so a
     * connection holds no plaintext between reads; else this connection's own.
     */
    protected fun tlsPlaintexts(): ReadBufferSource =
        if (config.bufferFactory === TcpConfig.Default.bufferFactory) sharedSeatReads else readBufferSource

    /**
     * Where TLS keeps the part of a record that has not all arrived: with the default factory the process's shared pool of
     * record-sized buffers, so a connection waiting for the rest of one holds that much and no more; else the same pool as
     * [tlsPlaintexts].
     */
    internal fun tlsPartials(): ReadBufferSource =
        if (config.bufferFactory === TcpConfig.Default.bufferFactory) sharedPartialRecords else readBufferSource

    /**
     * TLS's raw read: the next ciphertext into the buffer [room] gives, which is asked for once bytes are there when the
     * link can wait without one. This default (NIO2 owns a buffer while it waits) asks first.
     */
    internal open suspend fun readCiphertext(
        room: CiphertextRoom,
        timeout: Duration,
    ): Int = read(room.room(), timeout)

    /** Read buffers this connection's own pool allocated: what it keeps once its reads are done. */
    internal val ownReadBuffersAllocated: Long get() = readBufferSource.allocated

    override val readPolicy: Deadline get() = config.readPolicy
    override val maxFrameBytes: ByteCount get() = config.maxFrameBytes
    override val writePolicy: Deadline get() = config.writePolicy

    protected val isSocketInitialized: Boolean
        get() = ::socket.isInitialized

    /** False from the moment [close] begins, not from when the channel finishes closing: a read ended by that close sees it. */
    override val isOpen: Boolean
        get() =
            try {
                closeState.get() == CloseState.Open && isSocketInitialized && socket.isOpen
            } catch (e: Throwable) {
                false
            }

    override suspend fun localPort(): ConnectionPort = connectionPortOf((socket.localAddressOrNull() as? InetSocketAddress)?.port ?: 0)

    abstract suspend fun read(
        buffer: BaseJvmBuffer,
        timeout: Duration,
    ): Int

    /**
     * Raw socket write bypassing TLS handler dispatch.
     * Used by JvmTlsHandler to send encrypted data directly to the socket.
     */
    internal abstract suspend fun rawSocketWrite(
        buffer: BaseJvmBuffer,
        timeout: Duration,
    ): Int

    /** Suspends until every plain write made before is over, and takes no more. Under TLS the handler keeps the order itself, and this returns. */
    internal abstract suspend fun endPlainWrites()

    /** Pooled direct staging for the buffers the channel cannot take as they are. */
    private val stagings = lazy { ReadBufferSource(config) }

    /** [bytes] of a write were copied because the channel cannot take the memory they are in: for the engine's write tally. */
    internal open fun staged(bytes: Int) = Unit

    /**
     * Sends [buffer] through [send], which takes a JVM buffer. A JVM buffer goes as it is, zero-copy, and the channel
     * moves its position. Any other [ReadBuffer] is copied by absolute index, [WRITE_STAGING_CHUNK] bytes at a time,
     * into a pooled buffer that [send] takes; the source is only read, and its position moves once per chunk, past
     * the bytes [send] took. A chunk [send] took only part of ends the write.
     */
    internal suspend fun writeAny(
        buffer: ReadBuffer,
        send: suspend (BaseJvmBuffer) -> BytesWritten,
    ): BytesWritten {
        val jvm = buffer.unwrapFully()
        if (jvm is BaseJvmBuffer) return send(jvm)
        val pieces = Staging(buffer.remaining())
        var total = 0
        try {
            while (buffer.hasRemaining()) {
                val piece = minOf(buffer.remaining(), pieces.bytes)
                val taken = send(pieces.put(buffer, buffer.position(), piece)).count
                buffer.position(buffer.position() + taken)
                total += taken
                if (taken < piece) break
            }
        } catch (passed: TransportException) {
            throw passed.afterSending(total.toLong())
        } finally {
            pieces.free()
        }
        return BytesWritten(total)
    }

    /** One pooled buffer, big enough for a piece of a message of [most] bytes, that memory the channel cannot take is copied into. */
    internal inner class Staging(
        most: Int,
    ) : StagedPieces {
        private val room = stagings.value.acquire(minOf(most, WRITE_STAGING_CHUNK).bytes)

        override val bytes: Int get() = WRITE_STAGING_CHUNK

        override fun takes(buffer: ReadBuffer): Boolean = buffer !is BaseJvmBuffer

        override fun put(
            source: ReadBuffer,
            from: Int,
            length: Int,
        ): BaseJvmBuffer {
            val target = room.unwrapFully() as BaseJvmBuffer
            target.byteBuffer.clear()
            target.set(0, source, from, length)
            staged(length)
            target.byteBuffer.limit(length)
            return target
        }

        fun free() = room.freeNativeMemory()
    }

    protected suspend fun initTls(
        host: Host,
        port: Port,
        config: TlsConfig,
        timeout: Duration,
    ) {
        val handler =
            JvmTlsHandler(
                config = config,
                side = TlsSide.Client(host, port),
                rawRead = { room, t -> this.readCiphertext(room, t) },
                rawWrite = { buf, t -> this.rawSocketWrite(buf, t) },
                bufferFactory = this.config.bufferFactory,
                plaintexts = tlsPlaintexts(),
                partials = tlsPartials(),
                ciphertextBytes = readChunk,
                answerWithin = writePolicy.toDuration(),
                onCut = { cutLink() },
                clock = this.config.clocks.monotonic,
            )
        try {
            handler.handshake(timeout)
        } catch (e: Throwable) {
            // A failed or cancelled handshake leaves no connection to close the handler: what it holds goes back here.
            handler.release()
            throw e
        }
        this.tlsHandler = handler
    }

    /**
     * The end of this connection's memory: what TLS keeps and the pools this connection made (reads, write staging) go back to
     * the factory, and what is still out (a read in flight) is freed when it comes back. Once the connection is closed,
     * aborted, or failed to open. The shared pools of the default factory are the process's and stay.
     *
     * Known limit: a buffer the app itself frees after the connection closed (a retained read, say) goes back to the closed
     * pool, because the buffer library's pool has no close; nothing reuses it there. The next buffer release is to close that gap.
     */
    protected fun releaseBuffers() {
        tlsHandler?.release()
        scopedSends.close()
        if (ownReads.isInitialized()) ownReads.value.close()
        if (stagings.isInitialized()) stagings.value.close()
    }

    /**
     * The most bytes one read takes, and so what a pending read holds: [com.ditchoom.transport.IoTuning.readBufferSize], never the socket's
     * SO_RCVBUF. Each connection with a read outstanding pins its buffer, and SO_RCVBUF is the kernel's window, not a
     * read's size: 2 MB on a Pixel, where ART keeps direct buffers in the Java heap, ran 128 connections out of memory.
     */
    internal val readChunk: Int get() = config.io.readBufferSize.toIntClamped()

    protected fun applySocketOptions(options: TcpOptions) = socket.applyTcpOptions(options)

    private sealed interface CloseState {
        data object Open : CloseState

        data object Closing : CloseState

        data object Closed : CloseState
    }

    private val closeState = AtomicReference<CloseState>(CloseState.Open)

    /**
     * What a read that saw end of stream failed with. Closing shuts the input down first, which ends a parked
     * read exactly as a peer's FIN does; the state is set before that shutdown, so only a FIN that arrived
     * while the socket was still open is [TransportFailure.Closed.EndOfStream].
     */
    internal fun endOfStream(): TransportException =
        when (closeState.get()) {
            CloseState.Open -> TransportException(TransportFailure.Closed.EndOfStream)
            CloseState.Closing, CloseState.Closed -> TransportException(ClosedFault.ClosedDuring(SocketOperation.Read))
        }

    /** The socket's state, for a test failure that needs to say what this side was doing. */
    override fun toString() = "${this::class.simpleName}(close=${closeState.get()}, open=$isOpen, tls=${tlsHandler != null})"

    /** Ends our direction after every byte written: close_notify first under TLS, then a FIN. Reads go on. */
    final override suspend fun closeWrite(): Outcome<Unit, TransferFailed> =
        endingOurDirection(writesLeft = { endPlainWrites() }) {
            offTheAndroidMainThread {
                if (!isOpen) throw TransportException(ClosedFault.Closed)
                // The JDK answers success to a shutdown of a socket the peer reset (it swallows ENOTCONN): ask the link first. Under TLS the
                // close_notify below is a write, which a reset socket refuses.
                val reads = scopedReads
                if (tlsHandler == null && reads is ChunkedReads && reads.lookForLoss() is LinkLoss.Seen) {
                    throw TransportException(TransportFailure.Closed.ConnectionReset())
                }
                // A goodbye that failed or was cancelled partway (a close_notify record half written) cannot be sent again, and a FIN after
                // it would be read as truncation: the link is aborted, and a second call is not success. So is one the peer does not take
                // within the goodbye's limit, which counts from its turn: a write before it has its own bound.
                ourDirection.endWith(abort = ::abort) { begins ->
                    val limit = goodbyeLimit(writePolicy)
                    when (tlsHandler?.sendCloseNotify(limit, begins)) {
                        null, CloseNotifyEnd.Sent, CloseNotifyEnd.AlreadySent -> Unit
                        CloseNotifyEnd.WriteCut ->
                            throw TransportException(
                                TlsFault.IoFailed(
                                    TlsIoPhase.Shutdown,
                                    PlatformDetail.Text("an earlier write was cut, so our direction has no clean end"),
                                ),
                            )
                        CloseNotifyEnd.AlertCut ->
                            throw TransportException(TransportFailure.Timeout.Write(limit, LocalStall.Unsupported, bytesTaken = 0))
                    }
                    begins()
                    endOurOutput()
                }
            }
        }

    /**
     * The FIN itself, once every byte is written. Here, on the caller's thread: a channel no loop owns has no other reader to hold up.
     * A seat's override runs it on its loop's thread (see `SeatTcpConnection`).
     */
    protected open suspend fun endOurOutput() = socket.shutdownOutputNow()

    /** Whether this side ended its own direction ([closeWrite]). */
    private val ourDirection = OurDirection()

    /**
     * What one caller alone takes. The goodbye: said by [sayGoodbye], or given up by [abort]. The channel's end, by the first close: a later
     * one is only another ask, and the first one's goodbye and drain go on. A channel closed under them with bytes unread would reset the
     * connection and cost the peer what it had not read.
     */
    private val steps = EndingSteps()

    /** Completed when the goodbye is over and told: a second close waits for it, so it never closes the channel under the first's goodbye. */
    private val goodbyeOver = CompletableDeferred<Unit>()

    /** Closed to callers from now: no new write is taken, and [isOpen] is false. The channel closes when [close] finishes. */
    protected fun markClosing() {
        closeState.compareAndSet(CloseState.Open, CloseState.Closing)
    }

    /**
     * Our TLS goodbye at a close: close_notify after every byte already written, given up at [limit] on the config's clock
     * (never waiting for the peer's own), and the outcome told to the observer. Nothing for a connection without TLS, and
     * once for one. [gaveUp] runs when the limit came first: a message, or the alert, is part out.
     */
    protected suspend fun sayGoodbye(
        limit: Duration,
        gaveUp: () -> Unit,
    ) {
        val handler = tlsHandler ?: return
        if (!steps.decideGoodbye()) return withContext(NonCancellable) { goodbyeOver.await() }
        val clock = config.clocks.monotonic
        val outcome =
            withContext(NonCancellable) {
                try {
                    coroutineScope {
                        val saying = async(start = CoroutineStart.LAZY) { offTheAndroidMainThread { handler.sayGoodbye() } }
                        // Sleeping before the goodbye begins, so the limit counts from its first step.
                        val timer =
                            launch(start = CoroutineStart.UNDISPATCHED) {
                                clock.sleepUntil(clock.now().after(limit))
                                saying.cancel()
                            }
                        try {
                            saying.await()
                        } catch (_: CancellationException) {
                            GoodbyeOutcome.LimitReached
                        } finally {
                            timer.cancel()
                        }
                    }
                } catch (_: Throwable) {
                    GoodbyeOutcome.PeerGone
                }
            }
        try {
            if (outcome == GoodbyeOutcome.LimitReached) gaveUp()
            (scopedReads as? TcpReads)?.goodbye(outcome)
        } finally {
            goodbyeOver.complete(Unit)
        }
    }

    override suspend fun close() {
        scopedReads.askedClose(CloseWaits.Nothing)
        closeState.compareAndSet(CloseState.Open, CloseState.Closing)
        tlsHandler?.let {
            try {
                it.closeOutbound()
            } catch (_: Throwable) {
            }
        }
        try {
            if (isSocketInitialized && steps.endChannel()) closeChannel()
        } finally {
            releaseBuffers()
            // The end is told last: after the connection's pools gave their memory back, so what it tells is still held is what is out.
            scopedReads.close()
            closeState.set(CloseState.Closed)
        }
    }

    /** Ends the channel at a close: closed on return, unless a subclass hands it to something that closes it soon after. */
    internal open suspend fun closeChannel() = socket.aClose()

    /**
     * Resets the connection now (see [TcpConnection.abort]): closed to callers at once, the reset itself a command the owning
     * loop runs on its next turn. Nothing is staged for a read or a write; they pay nothing for this being here.
     */
    override fun abort() = resetWith(GoodbyeOutcome.Aborted)

    /** The reset, with what became of our TLS goodbye when none was decided. */
    private fun resetWith(goodbye: GoodbyeOutcome) {
        steps.resetting(
            goodbyeOver,
            givesUp = { (tlsHandler != null && steps.decideGoodbye()).also { if (it) (scopedReads as? TcpReads)?.goodbye(goodbye) } },
        ) {
            scopedReads.askedClose(CloseWaits.Immediate)
            closeState.compareAndSet(CloseState.Open, CloseState.Closing)
            resetNow()
        }
        releaseBuffers()
        scopedReads.close()
        closeState.set(CloseState.Closed)
    }

    /** A message was cut under TLS: the connection is reset, since nothing can follow a part. As [abort], which the seat tells its reason. */
    internal open fun cutLink() = resetWith(GoodbyeOutcome.Cut)

    /** Ends the channel with a reset, whatever its owner is: the seat queues it for its loop. */
    protected abstract fun resetNow()

    private companion object {
        /** The most bytes of a message staged at once, so a large foreign buffer never holds a large pooled buffer. */
        const val WRITE_STAGING_CHUNK = 64 * 1024
    }
}

/**
 * TCP_NODELAY, which no option turns off: each awaited write goes out at once. A dialled socket has it before it connects (a
 * connection a peer reset as it was made refuses the option afterwards, and that would end the dial as a failure of its own);
 * an accepted one as it is adopted.
 */
internal fun NetworkChannel.applyNoDelay() = setOption(StandardSocketOptions.TCP_NODELAY, true)

/** The TCP [options] on this channel, a connecting socket's and an accepted one's alike. */
internal fun NetworkChannel.applyTcpOptions(options: TcpOptions) {
    for (option in options.enabled) {
        when (option) {
            TcpOption.ReuseAddress -> setOption(StandardSocketOptions.SO_REUSEADDR, true)
            TcpOption.KeepAlive -> setOption(StandardSocketOptions.SO_KEEPALIVE, true)
        }
    }
    (options.receiveBuffer as? KernelBuffer.Bytes)?.let { setOption(StandardSocketOptions.SO_RCVBUF, it.size.toIntClamped()) }
    (options.sendBuffer as? KernelBuffer.Bytes)?.let { setOption(StandardSocketOptions.SO_SNDBUF, it.size.toIntClamped()) }
}

/** What setting the options on an accepted socket came to. */
internal sealed interface AcceptedOptions {
    data object Applied : AcceptedOptions

    /**
     * The peer reset the connection before the accept, and the system refuses every option on such a socket ([refusal] is its answer).
     * That is the peer's doing, not a reason to refuse the connection: it is handed over with what the peer wrote before it reset,
     * and its reads tell the reset.
     */
    class PeerEnded(
        val refusal: java.io.IOException,
    ) : AcceptedOptions
}

/**
 * [applyNoDelay] and [applyTcpOptions] on an accepted socket. macOS refuses every option on a connection that was reset before the
 * accept, which is [AcceptedOptions.PeerEnded]. It is told by no-delay, not by the error's text: "on" is a valid value for every TCP
 * socket, so an open one that refuses it has ended. An option refused on a socket that still takes no-delay is a fault of its own and throws.
 */
internal fun NetworkChannel.applyToAccepted(options: TcpOptions): AcceptedOptions =
    when (val before = noDelayOnAccepted()) {
        is AcceptedOptions.PeerEnded -> before
        AcceptedOptions.Applied ->
            try {
                applyTcpOptions(options)
                AcceptedOptions.Applied
            } catch (e: java.io.IOException) {
                when (val now = noDelayOnAccepted()) {
                    is AcceptedOptions.PeerEnded -> now
                    AcceptedOptions.Applied -> throw e
                }
            }
    }

private fun NetworkChannel.noDelayOnAccepted(): AcceptedOptions =
    try {
        applyNoDelay()
        AcceptedOptions.Applied
    } catch (e: java.io.IOException) {
        if (isOpen) AcceptedOptions.PeerEnded(e) else throw e
    }
