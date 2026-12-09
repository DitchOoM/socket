package com.ditchoom.socket.testkit

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.BytesWritten
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.outcome.LossKind
import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.InternalSocketApi
import com.ditchoom.socket.MemoryLink
import com.ditchoom.socket.ScopedReads
import com.ditchoom.socket.ScopedSends
import com.ditchoom.socket.Tls
import kotlin.time.Duration

/**
 * A [ClientSocket] whose peer is the test: it behaves as a real socket, because the read and send verbs, their guards, unread
 * bytes, deadlines and close are the real ones, over bytes held in memory. It has no clock and no thread: a wait follows the
 * scheduler the test runs on, so `runTest`'s virtual time ends a deadline at once.
 *
 * ```
 * val socket = FakeClientSocket()
 * socket.enqueue("hello")
 * socket.finish()
 * codeUnderTest(socket)
 * assertEquals("ping", socket.sentText())
 * ```
 *
 * One [enqueue] is one chunk of what the code under test reads. What the peer does next comes after what was queued:
 * [finish], [reset], [lose] or [stallReads], in the order they are called. Sends succeed at once, unless the peer is gone or
 * [stallSends] holds them. Closing the socket ends a read or send that waits, as it does a real one.
 */
@OptIn(InternalSocketApi::class)
open class FakeClientSocket internal constructor(
    final override val readPolicy: ReadPolicy,
    final override val writePolicy: WritePolicy,
    private val link: MemoryLink,
) : ClientSocket {
    constructor(
        readPolicy: ReadPolicy = ReadPolicy.UntilClosed,
        writePolicy: WritePolicy = WritePolicy.UntilClosed,
    ) : this(readPolicy, writePolicy, MemoryLink())

    private var open = true

    /** Plaintext: a fake carries no TLS. */
    override val tls: Tls get() = Tls.None

    override val scopedReads: ScopedReads get() = link.scopedReads
    override val scopedSends: ScopedSends get() = link.scopedSends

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
    fun sentText(): String = sent.let { it.readString(it.remaining()) }

    /** Sends wait from now on, for [resumeSends] or their deadline, which fails the send as on a socket: [afterBytes] of it have gone by then. */
    fun stallSends(afterBytes: Int = 0) = link.stallSends(afterBytes)

    /** Sends held go on, and later ones are not held. */
    fun resumeSends() = link.resumeSends()

    override val isOpen: Boolean get() = open

    @Suppress("OVERRIDE_DEPRECATION")
    override suspend fun read(deadline: Duration): ReadResult = link.read(deadline)

    override suspend fun write(
        buffer: ReadBuffer,
        deadline: Duration,
    ): BytesWritten = link.write(buffer, deadline)

    override suspend fun close() {
        open = false
        link.close()
    }

    override suspend fun localPort(): Int = LOCAL_PORT

    override suspend fun remotePort(): Int = REMOTE_PORT

    private companion object {
        const val LOCAL_PORT = 50_000
        const val REMOTE_PORT = 80
    }
}
