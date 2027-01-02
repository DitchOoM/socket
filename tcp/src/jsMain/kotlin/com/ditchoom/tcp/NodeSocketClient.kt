@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Sni
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.wrapNodeBuffer
import com.ditchoom.io.ChunkedSends
import com.ditchoom.io.Deadline
import com.ditchoom.io.LocalStall
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.chunk.Leases
import com.ditchoom.io.chunk.OwnedChunks
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.chunk.WriteCounting
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.sansio.CloseWaits
import com.ditchoom.sansio.after
import com.ditchoom.tcp.internal.seat.goodbyeLimit
import com.ditchoom.transport.AttemptVerdict
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.DialTarget
import com.ditchoom.transport.DialTransport
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.NetworkRefusal
import com.ditchoom.transport.PeerProof
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.ScopedSends
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.admitWithin
import com.ditchoom.transport.asThisDeviceSays
import com.ditchoom.transport.askedClose
import com.ditchoom.transport.closeGracefully
import com.ditchoom.transport.connectRace
import com.ditchoom.transport.endpointsOf
import com.ditchoom.transport.nodeModule
import com.ditchoom.transport.notPut
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.Tls
import com.ditchoom.transport.tls.TlsResumption
import com.ditchoom.transport.tls.TlsVersion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.launch
import kotlin.time.Duration

/**
 * System CA certificate paths for common Linux distributions.
 * Same paths used by LinuxTcpConnection for native TLS.
 */
private val SYSTEM_CA_PATHS =
    arrayOf(
        "/etc/ssl/certs/ca-certificates.crt", // Debian/Ubuntu
        "/etc/pki/tls/certs/ca-bundle.crt", // RHEL/Fedora/CentOS
        "/etc/ssl/ca-bundle.pem", // OpenSUSE
        "/etc/ssl/cert.pem", // Alpine/Arch
    )

// nodeModule() loads Node's modules on first use, so a bundler never resolves them and an ES module (no `require`) still reads them.
// These are only called at runtime on Node.js (guarded by isNodeJs / TLS checks).
private fun fsExistsSync(path: String): Boolean = nodeModule("fs").existsSync(path) as Boolean

private fun fsReadFileSync(
    path: String,
    encoding: String,
): String = nodeModule("fs").readFileSync(path, encoding) as String

@Suppress("UNCHECKED_CAST")
internal fun tlsRootCertificates(): Array<String> = nodeModule("tls").rootCertificates as Array<String>

/**
 * Lazily loads system CA certificates combined with Node's built-in root certificates.
 * Returns null if no system CA file is found (falls back to Node's built-in bundle).
 */
internal val systemCaCertificates: Array<String>? by lazy {
    // Find the first existing system CA bundle
    val systemCaPath =
        SYSTEM_CA_PATHS.firstOrNull { path ->
            try {
                fsExistsSync(path)
            } catch (_: Throwable) {
                false
            }
        } ?: return@lazy null

    // Read and parse the PEM file into individual certificates
    val pemContent =
        try {
            fsReadFileSync(systemCaPath, "utf8")
        } catch (_: Throwable) {
            return@lazy null
        }

    val systemCerts = pemCertificates(pemContent)

    // Combine with Node's built-in root certificates, deduplicate
    val nodeCerts =
        try {
            tlsRootCertificates().toSet()
        } catch (_: Throwable) {
            emptySet()
        }

    // The certificates NODE_EXTRA_CA_CERTS names are Node's own roots too (Node 24.5 and newer can list them); a bundle read from the
    // system must not leave them out, or a proxy's or a test's CA that Node trusts is untrusted here.
    val extraCerts =
        try {
            val tls = nodeModule("tls")
            if (tls.getCACertificates != null) {
                (tls.getCACertificates("extra") as Array<String>).toSet()
            } else {
                // Node before 22.15 cannot list them: read the file NODE_EXTRA_CA_CERTS names, as Node does at start. Without this a
                // user on Node 20 with a private CA is untrusted here, silently.
                extraCaFromEnvironment()
            }
        } catch (_: Throwable) {
            emptySet()
        }

    val combined = LinkedHashSet<String>(nodeCerts.size + systemCerts.size + extraCerts.size)
    combined.addAll(nodeCerts)
    combined.addAll(systemCerts)
    combined.addAll(extraCerts)
    combined.toTypedArray()
}

/** The certificates of a PEM [content], each as its own PEM text. */
internal fun pemCertificates(content: String): List<String> =
    content
        .split("-----END CERTIFICATE-----")
        .map { it.trim() }
        .filter { it.contains("-----BEGIN CERTIFICATE-----") }
        .map { it.substringFrom("-----BEGIN CERTIFICATE-----") + "\n-----END CERTIFICATE-----" }

/** The certificates of the file `NODE_EXTRA_CA_CERTS` names; none when it is unset or unreadable (Node itself only warns then). */
internal fun extraCaFromEnvironment(): Set<String> {
    val raw: dynamic = js("process.env.NODE_EXTRA_CA_CERTS")
    if (jsTypeOf(raw) != "string") return emptySet()
    val path = raw as String
    if (path.isEmpty()) return emptySet()
    return try {
        pemCertificates(fsReadFileSync(path, "utf8")).toSet()
    } catch (_: Throwable) {
        emptySet()
    }
}

/** Helper to extract from a marker within a string */
private fun String.substringFrom(marker: String): String {
    val idx = indexOf(marker)
    return if (idx >= 0) substring(idx) else this
}

/** The property of a Node TLS socket that holds the TCP socket beneath it, the one a reset must reach. */
internal const val TRANSPORT = "ditchoomTransport"

/**
 * Resets this connection where Node allows it, else destroys it. A `TLSSocket` cannot be reset (Node throws "This handle type
 * cannot be sent"), so its TCP socket beneath is reset instead; that socket's close then ends the TLS socket on its own. The TLS
 * socket itself must not be destroyed in the same turn: Node crashes (a segmentation fault) on it. A connection already gone
 * is left as it is.
 */
internal fun Socket.resetOrDestroy() {
    val transport = asDynamic()[TRANSPORT]?.unsafeCast<Socket>() ?: this
    val node = transport.asDynamic()
    when {
        node.resetAndDestroy == undefined -> destroy()
        node.destroyed != true -> node.resetAndDestroy()
    }
}

/** Whether a message or our end is still to go: `end()` was not called, or not all before it left. */
private fun Socket.owesBytes(): Boolean = asDynamic().writableEnded != true || asDynamic().writableLength > 0

/** The goodbye timers of the connections that are ending: one child each while it runs, none once the connection is gone. */
internal val closeTimers = CoroutineScope(SupervisorJob() + Dispatchers.Default)

internal open class NodeSocket(
    /** The injected-once configuration tree, supplied at `allocate(config)` / accept time. */
    protected val config: TcpConfig = TcpConfig.Default,
) : TcpEngine {
    override val tls: Tls get() = acceptedTls

    override val given: EngineGiven get() = EngineGiven.of(EnginePart.No, EnginePart.No, EnginePart.No)

    /** Node shows no acknowledgement counter: what arrived at the peer is not known. */
    override fun arrivalAtClose(): ArrivalAtClose = ArrivalAtClose.Unseen

    /** What the handshake of a connection a server accepted settled; set once, before the connection is handed over. */
    internal var acceptedTls: Tls = Tls.None

    /** What is known of the peer: nothing until a dial's handshake is done, then what it and the data say. */
    protected var peer: PeerProof = PeerProof.None

    /** Whose a dialled socket is: a close or a reset ends it, whether the dial is still waiting or not. */
    protected val claim = SocketClaim<NodeDialled>()

    internal var isClosed = true
    internal var netSocket: Socket? = null

    /** What a read took just as it was cancelled or its deadline passed: the next read's, before [incomingMessageChannel]. */
    private val undelivered = ArrayDeque<SocketDataRead<ReadBuffer>>()
    internal val incomingMessageChannel =
        Channel<SocketDataRead<ReadBuffer>>(Channel.UNLIMITED, onUndeliveredElement = { undelivered.addLast(it) })

    /**
     * One data event's bytes, queued for the next read; the socket then pauses until a read wants more. Without the
     * pause Node reads on as fast as the peer sends and the queue grows without bound while nobody reads, and the
     * peer never sees TCP back-pressure: a caller that stops reading must stop the bytes, not only stop looking.
     */
    internal fun received(
        socket: Socket,
        buffer: ReadBuffer,
        length: Int,
    ) {
        peer = peer.opened()
        incomingMessageChannel.trySend(SocketDataRead(buffer, length))
        socket.pause()
    }

    internal var hadTransmissionError = false

    override val readPolicy: Deadline get() = config.readPolicy
    override val maxFrameBytes: ByteCount get() = config.maxFrameBytes
    override val writePolicy: Deadline get() = config.writePolicy

    override val isOpen: Boolean
        get() = netSocket != null && !isClosed

    override suspend fun localPort(): ConnectionPort = connectionPortOf(netSocket?.localPort ?: 0)

    override suspend fun remotePort(): ConnectionPort = connectionPortOf(netSocket?.remotePort ?: 0)

    private val linkReads =
        TcpReads(OwnedChunks(::readForScopes), Leases, config.maxFrameBytes, config.clocks.monotonic, config.bufferFactory).also {
            it.limitUnavailable(NoLimitReason.Node)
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

    private suspend fun readRaw(timeout: Duration): ReadBuffer {
        val socket =
            netSocket
                ?: throw TransportException(nodeClosure(hadTransmissionError))
        // Don't pre-check isOpen() — the channel may still have buffered data from
        // "data" events that fired before a "close" event set isClosed=true.
        // Draining the channel first prevents a race where fast-closing servers
        // (like Autobahn) send a response and close before read() is called.
        undelivered.removeFirstOrNull()?.let { return bytesOf(it) }
        // Each data event pauses the socket (see [received]): reading takes what is buffered, else lets one more in.
        if (incomingMessageChannel.isEmpty) socket.resume()
        // This read's own deadline surfaces as the uniform timeout type (RFC_READ_TIMEOUT_CONTRACT §4.1,
        // Axis 3); a caller's enclosing timeout stays the caller's cancellation. Node reads are
        // non-destructive, so the connection stays usable either way.
        val waited =
            withinDeadline(config.clocks.monotonic, timeout) {
                try {
                    incomingMessageChannel.receive()
                } catch (e: ClosedReceiveChannelException) {
                    throw TransportException(nodeClosure(hadTransmissionError), e)
                }
            }
        val message =
            when (waited) {
                is WithinDeadline.Completed -> waited.value
                WithinDeadline.Expired ->
                    undelivered.removeFirstOrNull()
                        ?: throw TransportException(TransportFailure.Timeout.Read(timeout, LocalStall.Unsupported))
            }
        return bytesOf(message)
    }

    private fun bytesOf(message: SocketDataRead<ReadBuffer>): ReadBuffer {
        if (message.bytesRead < 0) {
            throw TransportException(nodeClosure(hadTransmissionError))
        }
        return message.result
    }

    /**
     * Every write on this socket: one goes out at once when the socket is free, and writes that arrive while one is
     * in flight leave together, corked and flushed as one `writev` (opportunistic packing). Built on the first write.
     */
    private var packer: PackingWriter? = null
    private var packedSocket: Socket? = null
    private val gatherSinks = ArrayList<NodeGatherSink>(1)

    /** The writer for the queue's runs: the open socket's. */
    private fun packerNow(): PackingWriter? {
        val socket = netSocket
        return if (socket == null || !isOpen || ourDirection.isEnded()) null else packerFor(socket)
    }

    private fun packerFor(socket: Socket): PackingWriter {
        packer?.takeIf { packedSocket === socket }?.let { return it }
        val sink =
            NodeGatherSink(
                socket,
                config.bufferFactory,
                failure = ::writeFailure,
                closeLink = {
                    cutSocket(socket)
                    if (netSocket === socket) netSocket = null
                },
            )
        return PackingWriter(sink, WriteCounting.tally("node")) { cont, result -> cont.resumeWith(result) }.also {
            sink.writer = it
            gatherSinks.add(sink)
            packer = it
            packedSocket = socket
        }
    }

    /**
     * Whether a write within [deadline] is over before it begins: Node never says at the call how much the system took, so one whose bound has passed
     * could only be cut. Nothing of it goes, and the link stays as it was.
     */
    private fun beginsNothing(deadline: Duration): Boolean = !deadline.isPositive()

    /** The buffers are corked together and flushed by one `uncork`, which Node writes as one `writev`. */
    private suspend fun gathered(
        buffers: List<ReadBuffer>,
        deadline: Duration,
    ) {
        val socket = netSocket
        if (socket == null || !isOpen) {
            throw gone()
        }
        ourDirection.refuseWrite()
        val written =
            if (beginsNothing(deadline)) {
                Written.Nothing
            } else {
                packerFor(socket).writeGroupWithin(buffers, deadline, config.clocks.monotonic)
            }
        written.orPassed { throw expired(socket, it, deadline) }.let { }
        buffers.movedPastWritten()
    }

    /** The timeout of a write whose [deadline] passed: one with a part of it out ends the connection, one with none of it sent leaves it as it is. */
    private fun expired(
        socket: Socket,
        left: Int,
        deadline: Duration,
    ): TransportException {
        if (left > 0) {
            cutSocket(socket)
            netSocket = null
        }
        return TransportException(TransportFailure.Timeout.Write(deadline, LocalStall.Unsupported, left.toLong()))
    }

    private suspend fun writeWhole(
        buffer: ReadBuffer,
        deadline: Duration,
    ) {
        val socket = netSocket
        if (socket == null || !isOpen) {
            throw gone()
        }
        ourDirection.refuseWrite()
        // Back-pressure: a write returns once Node flushed its bytes to the OS, which a peer that isn't draining delays, so the writer
        // suspends rather than letting bytes pile up in Node's unbounded queue.
        val written =
            if (beginsNothing(deadline)) Written.Nothing else packerFor(socket).writeWithin(buffer, deadline, config.clocks.monotonic)
        val count = written.orPassed { throw expired(socket, it, deadline) }
        // Moved by the caller that owns the buffer again, only once Node flushed its bytes.
        buffer.position(buffer.position() + count)
    }

    /**
     * Ends the incoming stream with [cause], which a read throws once the buffered data is drained:
     * [TransportFailure.Closed.EndOfStream] for the peer's graceful close, the mapped Node error for a
     * reset or failure. The first cause wins, so the reason the connection ended is never overwritten
     * by the teardown that follows it.
     */
    internal fun endIncoming(cause: TransportException) {
        incomingMessageChannel.close(cause)
    }

    /**
     * Node closes this socket for an error, which [cause] tells: how the connection ended, for its reads (unless the peer had finished
     * before) and for its writes.
     */
    internal fun lostTo(cause: TransportException) {
        hadTransmissionError = true
        if (loss === Loss.None) loss = Loss.Seen(cause)
        endIncoming(cause)
    }

    /** What Node said the connection was lost to, the first it said; no read need have seen it. */
    private var loss: Loss = Loss.None

    private sealed interface Loss {
        data object None : Loss

        class Seen(
            val cause: TransportException,
        ) : Loss
    }

    /**
     * Why our direction takes nothing more on a socket that is gone. A connection the peer reset, or that was lost, ended with that,
     * whether or not a read saw it: not with a close of ours.
     */
    private fun gone(): TransportException =
        when (val seen = loss) {
            is Loss.Seen -> seen.cause
            Loss.None -> TransportException(nodeClosure(hadTransmissionError))
        }

    /**
     * What an [error] of Node's says of the write it was given to. Node closes a socket at the first error any call on it meets, and
     * libuv then cancels the write that was still out: that `ECANCELED` says only that the socket was closed under the write, so the
     * answer is what closed it. On Linux it is the read that hears a peer's reset first; macOS tells the write.
     */
    private fun writeFailure(error: dynamic): TransportException {
        val closedUnderIt = loss is Loss.Seen || ending == Ending.Ended
        return if (closedUnderIt && isCancelled(error)) gone() else wrapNodeError(error, WhileDialing.Not(SocketOperation.Write), peer)
    }

    /** Ends our direction (`end()`: close_notify under TLS, then a FIN) after what was written; reads go on. */
    override suspend fun closeWrite(): Outcome<Unit, TransferFailed> =
        endingOurDirection(writesLeft = { packerNow()?.endWrites() }) {
            val socket = netSocket
            if (socket == null || !isOpen) {
                throw gone()
            }
            // The first call ends our direction; a second sends nothing.
            if (ourDirection.end()) socket.end {}
        }

    /** Whether this side ended its own direction ([closeWrite]): a write after it is refused. */
    private val ourDirection = OurDirection()

    /**
     * How the socket's life ends, in one place: it is destroyed exactly once, whichever of a failure, a drain's end, its limit or an
     * [abort] comes first. A socket destroyed with bytes the peer sent unread resets the connection, and a reset lets the peer's
     * system throw away what it has not read: our last message and our TLS close_notify. So a graceful close does not destroy: it
     * ends our direction (`end()`: the close_notify under TLS, then a FIN), reads and drops what the peer still sends until the
     * peer's end, an error or the goodbye's limit on the connection's own clock, and only then destroys.
     */
    private sealed interface Ending {
        /** Nothing ended it yet. */
        data object Open : Ending

        /** Our direction ended and the peer's bytes are read and dropped; [timer] is the limit, running on the connection's clock. */
        class Draining(
            val timer: Job,
        ) : Ending

        /** Destroyed (or reset): nothing more happens to the socket. */
        data object Ended : Ending
    }

    private var ending: Ending = Ending.Open

    /** Told once, when the socket is gone: a server forgets the connection then. */
    internal var onReleased: (() -> Unit)? = null

    /** A failure (a read error, a write deadline blown, the peer's close): the socket is destroyed at once, and reads already have their cause. */
    fun cleanSocket(socket: Socket) {
        endIncoming(TransportException(ClosedFault.ClosedDuring(SocketOperation.Read)))
        release(socket, reset = false)
    }

    /** A write stopped with a part of its message out: [socket] is reset, since a FIN would tell the peer that the part is all. */
    private fun cutSocket(socket: Socket) {
        endIncoming(TransportException(ClosedFault.ClosedDuring(SocketOperation.Read)))
        release(socket, reset = true)
    }

    /**
     * A graceful close: ends our direction after everything written, then drops what the peer still sends until its end, an error
     * or [goodbyeLimit] on the connection's clock, and destroys the socket. Returns at once. A close of a socket already closing or
     * gone changes nothing.
     */
    internal fun endGracefully(socket: Socket) {
        if (ending != Ending.Open) return
        endIncoming(TransportException(ClosedFault.ClosedDuring(SocketOperation.Read)))
        isClosed = true
        if (socket.asDynamic().destroyed == true) {
            release(socket, reset = false)
            return
        }
        val clock = config.clocks.monotonic
        // The limit counts from this close, read here: read in the coroutine it would be read whenever the timer's turn came.
        val until = clock.now().after(goodbyeLimit(writePolicy))
        // Whatever the open socket listened for is replaced: reads have their end, and what arrives now is dropped, not kept.
        socket.removeAllListeners()
        socket.on("data") { _ -> }
        // The peer's end while ours is still to come ends reads only: Node closes the socket by itself once ours is out.
        socket.on("end") { _ -> if (!socket.owesBytes()) release(socket, reset = false) }
        socket.on("error") { _ -> release(socket, reset = false) }
        socket.on("close") { _ -> release(socket, reset = false) }
        ending =
            Ending.Draining(
                closeTimers.launch {
                    clock.sleepUntil(until)
                    // An end now would tell the peer that what it has is all.
                    release(socket, reset = socket.owesBytes())
                },
            )
        // A draining socket does not hold the process open (its timer is Node's own and does, for at most the limit).
        socket.unref()
        // Our direction ends behind the message with a part out, which goes on; writes with nothing out fail.
        val writer = packer
        if (writer == null) {
            socket.end {}
        } else {
            writer.finish(TransportException(ClosedFault.Closed)) { if (ending is Ending.Draining) socket.end {} }
        }
        // A paused stream never ends: reading goes on, and the bytes go nowhere.
        socket.resume()
    }

    /** What an open cancelled as its dial ends had won by then: nobody else has it. */
    protected fun letGoOfSocket() {
        netSocket?.let { release(it, reset = false) }
    }

    /** Destroys [socket] (a reset when [reset] and Node can) unless it is already gone. */
    private fun release(
        socket: Socket,
        reset: Boolean,
    ) {
        val before = ending
        if (before == Ending.Ended) return
        ending = Ending.Ended
        if (before is Ending.Draining) before.timer.cancel()
        isClosed = true
        socket.removeAllListeners()
        // A write still queued fails once more as the socket goes (EPIPE behind a peer's end), even after its `close`, and an `error`
        // with no listener would be thrown at the process: this one listener, which keeps nothing, is all that stays.
        socket.on("error") { _ -> }
        // Before the socket goes: a TLS socket whose transport was reset is not touched again, so it is told first.
        socket.unref()
        // A reset asked while our `end()` is still being sent is refused by libuv and leaves the handle open for good (the process
        // then never exits), so that one window only destroys: the FIN is on its way already.
        val node = socket.asDynamic()
        val shutdownInFlight = node.writableEnded == true && node.writableFinished != true && node.writableLength == 0
        if (reset && !shutdownInFlight) socket.resetOrDestroy() else socket.destroy()
        // Nothing goes any more: a message that was still on its way fails. Only now, since a close of the writer ends the wait for it.
        packer?.close(if (before is Ending.Draining) TransportException(ClosedFault.Closed) else gone())
        gatherSinks.removeAll { sink -> (sink.socket === socket).also { mine -> if (mine) sink.release() } }
        onReleased?.invoke()
        onReleased = null
    }

    override suspend fun close() {
        // What is queued leaves first, in the background (the caller's close returns at once); then the link closes.
        scopedSends.closeGracefully(scopedReads, writePolicy) { closeNow() }
    }

    private suspend fun closeNow() {
        claim.end()
        scopedReads.close()
        scopedSends.close()
        val socket = netSocket ?: return
        endGracefully(socket)
    }

    /**
     * Resets the connection: the TCP socket is reset (`resetAndDestroy()`, Node 18.3+), which drops what is queued and sends an
     * RST, plain or under TLS alike; a Node without it can only destroy, which ends the connection as a close would. Node refuses
     * `resetAndDestroy()` on a `TLSSocket` (its handle is the TLS layer, not a TCP handle), so a TLS connection keeps the TCP socket
     * beneath it ([TRANSPORT]): the client makes it itself and hands it to `tls.connect`, a server pairs it with the TLS socket
     * by the peer's address. Reads and writes parked on the socket fail closed. Never throws; a second abort changes nothing.
     * One window only destroys, so the peer sees an end and not a reset: our own `end()` still being sent (a close just asked).
     */
    override fun abort() {
        claim.end()
        val socket = netSocket
        // The reset comes first: failing a write whose bytes are in flight tears the socket down by a plain destroy ([NodeGatherSink]),
        // and a socket already destroyed cannot be reset any more.
        if (socket != null) {
            endIncoming(TransportException(ClosedFault.ClosedDuring(SocketOperation.Read)))
            release(socket, reset = true)
        }
        scopedReads.askedClose(CloseWaits.Immediate)
        scopedReads.close()
        scopedSends.close()
    }
}

/** A socket the dial won, for the claim: which one it is, the connection holds. */
internal data object NodeDialled : ClaimedSocket

internal class NodeTcpConnection internal constructor(
    config: TcpConfig,
    private val binding: NetworkBinding,
    private val trust: NodeTrust,
) : NodeSocket(config),
    TcpClientEngine {
    constructor(config: TcpConfig, binding: NetworkBinding) : this(config, binding, NodeTrust.Process)

    /** What the TLS handshake settled; set by [open] when the config asks for TLS. */
    internal var handshake: Tls = Tls.None
        private set

    override val tls: Tls get() = handshake

    override suspend fun open(to: Dial) {
        // `net.connect` has no option for a network: `localAddress` picks an address, not the way out.
        if (binding is NetworkBinding.To) throw notPut(Dialed.Target(to), NetworkRefusal.CannotChoose)
        claim.dialing(::letGoOfSocket) {
            val won = asThisDeviceSays { dialled(to) }
            // With no wait in between: a socket the dial won is the connection's, or closed here.
            if (claim.give(NodeDialled) == SocketClaim.Given.TooLate) {
                won.destroy()
                throw closedWhileOpening(SocketOperation.Connect)
            }
            netSocket = won
            isClosed = false
        }
        claim.handedOver(SocketOperation.Connect)
        netSocket?.let(::hearDialled)
    }

    /** The socket the dial won, its TLS handshake over. */
    private suspend fun dialled(to: Dial): Socket {
        val tls = config.tls
        val check = tls?.certificateCheck
        // Node ends a connection whose chain it refuses only where a chain is asked for; every other check is ours alone.
        val chainIsNodes = check == null || check is CertificateCheck.Required
        val given =
            if (tls != null && check is CertificateCheck.Required) {
                trust.rootsFor(check.roots, walked = requiresAWalk(check, tls.clientIdentity))
            } else {
                RootsGiven.None
            }
        // A name is resolved here, by the same resolver and in the same RFC 8305 section 4 order as on every platform (Node's
        // `dns.lookup(host, { all: true, verbatim: true })`, see NodeHostResolver), so every attempt below dials one literal address.
        val endpoints = config.transport.endpointsOf(to).map { NodeEndpoint(it) }
        // One context for every attempt: the identity and, when the connection checks its server, the trust it checks against.
        val identityContext =
            when (val presented = tls?.clientIdentity) {
                is ClientIdentityUse.Presents ->
                    NodeIdentity.context(presented.identity) { if (given is RootsGiven.These) given.roots.applyTo(it) }
                ClientIdentityUse.None, null -> null
            }
        val netSocket =
            connectRace(
                candidates = endpoints,
                dialedOf = { it.dialedFor(to) },
                pacing = config.connectPacing,
                verdict = AttemptVerdict::of,
                close = { it.destroy() },
            ) { endpoint ->
                config.transport.admitWithin(endpoint.address, to, DialTransport.Stream)
                // servername carries the name for SNI whichever endpoint the bytes go to; an IP literal carries none (RFC 6066 3).
                val options =
                    Options(
                        port = endpoint.port,
                        host = endpoint.host,
                        onread = null,
                        rejectUnauthorized = chainIsNodes,
                        servername =
                            when (val sni = to.identity.sni) {
                                is Sni.Name -> sni.name.ascii
                                Sni.None -> null
                            },
                        alpnProtocols =
                            tls?.applicationProtocols?.takeIf { it.isNotEmpty() }?.let { offer ->
                                Array(offer.size) { offer[it].name }
                            },
                    )
                // Half-open: the peer's end ends our reads only, and ours is sent by shutdownWrite or close.
                options.asDynamic().allowHalfOpen = true
                // From the first moment, the handshake's too: Node sets it on the handle as the socket connects, so no write waits for an ACK.
                options.asDynamic().noDelay = true
                // The race is ours: Node's own (net.js autoSelectFamily, with its per-attempt timer) would race a literal against nothing,
                // and must never be on, whatever `net.setDefaultAutoSelectFamily` says.
                options.asDynamic().autoSelectFamily = false
                refuseRenegotiation(options)
                stateMinimumTlsVersion(options, clientMinimumTlsVersion)
                if (identityContext != null) {
                    options.asDynamic().secureContext = identityContext
                } else if (given is RootsGiven.These) {
                    options.asDynamic().secureContext = given.roots.context
                }
                val calendar = config.clocks.wall
                val sessions =
                    tls?.let { NodeSessions(trust.sessions(it.certificateCheck), TlsPeer.of(to.identity, to.primaryPort, it), calendar) }
                val wire =
                    if (sessions == null) {
                        NodeWire.Tcp
                    } else {
                        NodeWire.Tls(NodeServerCheck(tls.certificateCheck, to.identity, given, sessions, calendar))
                    }
                sessions?.offerOn(options)
                connect(
                    wire,
                    options,
                    config.connectTimeout,
                    tls?.applicationProtocols.orEmpty(),
                    endpoint.dialedFor(to),
                ) { sessions?.keepFrom(it) }
                    .also { connected ->
                        // On Linux a client whose ephemeral port equals the port it dialed on its own machine, with nothing listening,
                        // connects to itself (TCP simultaneous open): nothing is on the other end. That is a refusal.
                        if (connected.connectedToItself()) {
                            connected.destroy()
                            throw TransportException(
                                TransportFailure.Connect.Refused(endpoint.dialedFor(to), PlatformDetail.Text("connected to itself")),
                            )
                        }
                    }.also { sessions?.handshakeDone(it) }
            }
        if (tls != null) {
            handshake =
                try {
                    nodeHandshake(netSocket, tls).also { peer = PeerProof.atHandshakeEnd(it.version, tls.certificateCheck) }
                } catch (e: Throwable) {
                    netSocket.destroy()
                    throw e
                }
        }
        return netSocket
    }

    /** A dialled connection hears its [netSocket] from now on. */
    internal fun hearDialled(netSocket: Socket) {
        if (netSocket.resetAtConnect) {
            // Connected, then reset before the `connect` event: the connection's reads end with the reset, as after any reset.
            lostTo(TransportException(TransportFailure.Closed.ConnectionReset()))
            cleanSocket(netSocket)
            return
        }
        netSocket.applyTcpOptions(config.options)
        netSocket.on("data") { data ->
            val buffer = PlatformBuffer.wrapNodeBuffer(data)
            received(netSocket, buffer, buffer.remaining())
        }
        // Node tells the end of a socket with nothing left to read once, and a verifier may have taken longer than that.
        if (netSocket.asDynamic().readableEnded == true) endIncoming(TransportException(TransportFailure.Closed.EndOfStream))
        // The peer's end: reads drain what came before it, then end; this side may still write.
        netSocket.on("end") { _ -> endIncoming(TransportException(TransportFailure.Closed.EndOfStream)) }
        netSocket.on("error") { e ->
            lostTo(wrapNodeError(e, WhileDialing.Not(SocketOperation.Read), peer))
            cleanSocket(netSocket)
        }
        netSocket.on("close") { transmissionError ->
            hadTransmissionError = transmissionError.unsafeCast<Boolean>()
            // An error, if there was one, already ended the stream; otherwise the peer closed gracefully.
            endIncoming(TransportException(TransportFailure.Closed.EndOfStream))
            cleanSocket(netSocket)
        }
    }
}

/**
 * What [socket]'s completed TLS handshake settled: `alpnProtocol` is the picked name's octets, each as one char,
 * or `false` for none; `isSessionReused()` whether it resumed, and `getTLSTicket()` the ticket a TLS 1.2 resumption used.
 */
private fun nodeHandshake(
    socket: Socket,
    tls: TlsConfig,
): Tls.Negotiated {
    val picked = socket.asDynamic().alpnProtocol as? String
    val negotiation = if (picked.isNullOrEmpty()) tls.noneAgreed() else tls.agreedOn(picked, ApplicationProtocol::octetString)
    val version =
        // Concatenated, not cast: a missing protocol (null, undefined) reads "null" or "undefined" and reaches the same fault below.
        when (val protocol = "" + socket.asDynamic().getProtocol()) {
            "TLSv1" -> TlsVersion.Tls10
            "TLSv1.1" -> TlsVersion.Tls11
            "TLSv1.2" -> TlsVersion.Tls12
            "TLSv1.3" -> TlsVersion.Tls13
            else -> throw TransportException(TlsFault.NotATlsVersion(protocol))
        }
    val resumption =
        when {
            socket.asDynamic().isSessionReused() != true -> TlsResumption.Full
            version == TlsVersion.Tls13 || socket.asDynamic().getTLSTicket() != undefined -> TlsResumption.Ticket
            else -> TlsResumption.SessionId
        }
    return Tls.Negotiated(negotiation, version, resumption)
}

/** What one attempt of the race dials: one literal address, which an observed connect tells as its own attempt. */
private class NodeEndpoint(
    val address: SocketAddress,
) : DialTarget {
    override val dialAddress: IpAddress get() = address.ip
    override val dialPort: Int get() = address.port.number

    /** With a zone Node does not list, the address as it was given: the system answers for it. */
    val host: String
        get() =
            when (val text = nodeAddress(address.ip, NodeHost.running, ::nodeInterfaces)) {
                is NodeAddress.Text -> text.text
                is NodeAddress.NoInterface -> address.ip.toString()
            }
    val port: Int get() = address.port.number

    /** What an attempt at this endpoint tells a failure it was dialing. */
    fun dialedFor(to: Dial): Dialed = Dialed.Endpoint(address, to)
}

/**
 * The TCP options on this socket, a dialled one's and an accepted one's alike. No-delay is not set here: it is the `noDelay: true` of
 * `net.connect` and of the server's options, which Node applies as the socket is made, before any handshake byte.
 */
internal fun Socket.applyTcpOptions(options: TcpOptions) {
    // Not on the public `Socket` external, to keep the library's API as it was.
    if (TcpOption.KeepAlive in options.enabled) asDynamic().setKeepAlive(true)
}

/** Whether this connected socket has the same address and port at both ends: a connection to itself. */
private fun Socket.connectedToItself(): Boolean {
    val self = asDynamic()
    return self.localAddress != undefined && self.localAddress == self.remoteAddress && self.localPort == self.remotePort
}
