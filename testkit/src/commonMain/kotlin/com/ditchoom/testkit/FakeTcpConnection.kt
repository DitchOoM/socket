@file:OptIn(InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.testkit

import com.ditchoom.address.Port
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DEFAULT_MAX_FRAME_BYTES
import com.ditchoom.buffer.readText
import com.ditchoom.io.ChunkedSends
import com.ditchoom.io.Clocks
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.transferFailed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.tcp.ArrivalAtClose
import com.ditchoom.tcp.ConnectionEnds
import com.ditchoom.tcp.ConnectionPort
import com.ditchoom.tcp.EngineGiven
import com.ditchoom.tcp.MemoryLink
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpEngine
import com.ditchoom.tcp.asConnection
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.tls.Tls

/**
 * The engine of a [TcpConnection] whose peer is the test ([connection] is the connection): it behaves as a real socket, because the read and send verbs, their guards, unread
 * bytes, deadlines and close are the real ones, over bytes held in memory. It has no clock and no thread: a wait follows the
 * scheduler the test runs on, so `runTest`'s virtual time ends a deadline at once.
 *
 * ```
 * val socket = FakeTcpConnection()
 * socket.enqueue("hello")
 * socket.finish()
 * codeUnderTest(socket.connection)
 * assertEquals("ping", socket.sentText())
 * ```
 *
 * One [enqueue] is one chunk of what the code under test reads. What the peer does next comes after what was queued:
 * [finish], [reset], [lose] or [stallReads], in the order they are called. Sends succeed at once, unless the peer is gone or
 * [stallSends] holds them. Closing the socket ends a read or send that waits, as it does a real one.
 */
@OptIn(InternalSocketApi::class)
open class FakeTcpConnection internal constructor(
    final override val readPolicy: Deadline,
    final override val writePolicy: Deadline,
    private val link: MemoryLink,
) : TcpEngine {
    constructor(
        readPolicy: Deadline = Deadline.UntilClosed,
        writePolicy: Deadline = Deadline.UntilClosed,
    ) : this(readPolicy, writePolicy, MemoryLink())

    /** A fake whose read deadlines are measured on [clocks]: `testScheduler.virtualClocks()` under `runTest`. */
    constructor(
        readPolicy: Deadline,
        writePolicy: Deadline,
        clocks: Clocks,
    ) : this(readPolicy, writePolicy, MemoryLink(DEFAULT_MAX_FRAME_BYTES, {}, clocks.monotonic))

    private var open = true

    /** The connection an app holds over this fake: its ends are the fake's own ([LOCAL_PORT], [REMOTE_PORT]) and it carries no TLS. */
    val connection: TcpConnection by lazy {
        asConnection(ConnectionEnds(ConnectionPort.Known(LOCAL_PORT), ConnectionPort.Known(REMOTE_PORT)), Tls.None)
    }

    override val given: EngineGiven get() = EngineGiven.Bare

    /** The test is the peer and keeps everything sent: what this engine handed over is all there, and what it still owed the connection counts. */
    override fun arrivalAtClose(): ArrivalAtClose = ArrivalAtClose.All

    /** Plaintext: a fake carries no TLS. */
    override val tls: Tls get() = Tls.None

    override val scopedReads: ScopedReads get() = link.scopedReads
    override val scopedSends: ChunkedSends get() = link.scopedSends

    /** What the code under test reads next, as one chunk. [bytes] are copied. */
    fun enqueue(bytes: ReadBuffer) = link.enqueue(bytes)

    /** What the code under test reads next, as one chunk: [text] in UTF-8. */
    fun enqueue(text: String) = link.enqueue(text)

    /** After what was queued, the peer finishes: reads end with `End.PeerFinished`. */
    fun finish() = link.finish()

    /** After what was queued, the peer resets: reads end with `End.PeerReset`, and sends fail. */
    fun reset() = link.reset()

    /** After what was queued, the link is lost for [kind], any [LossKind]: reads and sends end with `End.Lost`. Queue part of a message first for a loss in the middle of it. */
    fun lose(kind: LossKind) = link.lose(kind)

    /** After what was queued, nothing arrives until [resumeReads]: a read waits, and its deadline passes in the test's time. Bytes queued after still arrive. */
    fun stallReads() = link.stallReads()

    /** The oldest [stallReads] ends. */
    fun resumeReads() = link.resumeReads()

    /** Everything sent so far, as a new buffer to read each time. */
    val sent: ReadBuffer get() = link.sent

    /** Everything sent so far, as UTF-8 text. */
    fun sentText(): String = sent.let { it.readText(it.remaining()) }

    /** Sends wait from now on, for [resumeSends] or their deadline, which fails the send as on a socket: [afterBytes] of it have gone by then. */
    fun stallSends(afterBytes: ByteCount = 0.bytes) = link.stallSends(afterBytes.toIntOrThrow().bytes)

    /** Sends held go on, and later ones are not held. */
    fun resumeSends() = link.resumeSends()

    override val isOpen: Boolean get() = open

    override suspend fun close() {
        open = false
        link.close()
    }

    /** A FIN: sends fail from now on, and reads go on. A closed socket has nothing left to end. */
    override suspend fun closeWrite(): Outcome<Unit, TransferFailed> {
        if (!open) return Outcome.failed(End.WeClosed(EndCode.None))
        // As every engine's closeWrite: what is queued leaves before our direction ends.
        val owed = link.scopedSends.flushed(Deadline.UntilClosed)
        if (owed is Failure) return Outcome.failed(transferFailed(owed))
        link.finishSends()
        return Outcome.ok(Unit)
    }

    /** What a reset does to a real socket here: the socket is closed and what waits on it ends, as [close] ends it. */
    override fun abort() {
        open = false
        link.abort()
    }

    override suspend fun localPort(): ConnectionPort = ConnectionPort.Known(LOCAL_PORT)

    override suspend fun remotePort(): ConnectionPort = ConnectionPort.Known(REMOTE_PORT)

    private companion object {
        val LOCAL_PORT = Port(50_000)
        val REMOTE_PORT = Port(80)
    }
}
