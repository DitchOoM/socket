@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.http.h3.OwnedStream
import com.ditchoom.http.h3.webtransport.RawStream
import com.ditchoom.http.h3.webtransport.SessionAdmit
import com.ditchoom.http.h3.webtransport.WebTransportSessionControl
import com.ditchoom.http.h3.webtransport.WebTransportSessionCore
import com.ditchoom.http.h3.webtransport.WebTransportSessionEnd
import com.ditchoom.http.h3.webtransport.WebTransportSessions
import com.ditchoom.http.h3.webtransport.run
import com.ditchoom.http.h3.webtransport.testSessions
import com.ditchoom.http.h3.webtransport.trySend
import com.ditchoom.io.Deadline
import com.ditchoom.io.WriteResult
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.TestScope
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

// The peer's end of a WebTransport session's CONNECT stream, scripted step by step, and the wire bytes a test writes
// with it: the fakes the session engine's Layer 1 tests run on (FakeStream presents it as the core's QuicStream).

/** What the endpoint did to the CONNECT stream, in the order the peer saw it. */
internal sealed interface EndpointDid {
    /** Wrote [bytes], with its FIN when [fin]. */
    data class Wrote(
        val bytes: List<Int>,
        val fin: Boolean,
    ) : EndpointDid

    /** Finished its sending direction alone. */
    data object Finished : EndpointDid

    /** RESET_STREAM with [code]. */
    data class Reset(
        val code: Long,
    ) : EndpointDid

    /** STOP_SENDING with [code]. */
    data class Stopped(
        val code: Long,
    ) : EndpointDid
}

/** A CONNECT stream's peer: each read takes the next scripted step, waiting for one when none is queued. */
internal class ConnectStreamPeer :
    OwnedStream,
    PeerSees {
    private sealed interface Step {
        class Bytes(
            val bytes: List<Int>,
        ) : Step

        data object Fin : Step

        data object Reset : Step

        class ResetWith(
            val code: Long,
        ) : Step

        class Gone(
            val end: QuicConnectionEnd,
        ) : Step
    }

    private val script = Channel<Step>(Channel.UNLIMITED)

    /** What the endpoint did, in order. */
    val did = mutableListOf<EndpointDid>()

    /** How many reads the endpoint made. */
    var reads = 0
        private set

    /** When set, QUIC holds what the peer sends: the read waiting is not woken until [turn], and a stop drops what is held. */
    private var held: ArrayDeque<Step>? = null

    /** From now on what the peer sends is held by QUIC until [turn], the loop's pass that wakes the reader. */
    fun holdUntilTurn() {
        held = ArrayDeque()
    }

    /** The loop's pass: what QUIC holds goes to the reader. Whether there was any. */
    fun turn(): Boolean {
        val now = held ?: return false
        val any = now.isNotEmpty()
        while (now.isNotEmpty()) script.trySend(now.removeFirst())
        return any
    }

    private fun step(step: Step) {
        val now = held
        if (now != null) now.addLast(step) else script.trySend(step)
    }

    fun send(bytes: List<Int>) {
        step(Step.Bytes(bytes))
    }

    fun fin() {
        step(Step.Fin)
    }

    /** RESET_STREAM; the fake core reports it with `H3_REQUEST_CANCELLED`. */
    fun reset() {
        script.trySend(Step.Reset)
    }

    /** RESET_STREAM with [code], which the fake core reports as it is. */
    fun resetWith(code: Long) {
        script.trySend(Step.ResetWith(code))
    }

    fun connectionGone(end: QuicConnectionEnd) {
        script.trySend(Step.Gone(end))
    }

    override val isOpen: Boolean get() = true
    override val readPolicy: Deadline = Deadline.UntilClosed
    override val writePolicy: Deadline = Deadline.Within(15.seconds)

    override suspend fun read(deadline: Duration): Outcome<ReadBuffer> {
        reads++
        // A read that waits for nothing takes what the peer already did, else its deadline passes at once, as the core's.
        val step =
            if (deadline == Duration.ZERO) {
                script.tryReceive().getOrNull() ?: kotlinx.coroutines.withTimeout(deadline) { script.receive() }
            } else {
                script.receive()
            }
        return when (step) {
            is Step.Bytes -> Outcome.ok(buffer(step.bytes))
            Step.Fin -> Outcome.failed(End.PeerFinished)
            Step.Reset -> Outcome.failed(End.PeerReset(EndCode.None))
            is Step.ResetWith -> throw PeerStreamReset(step.code)
            is Step.Gone -> throw PeerConnectionGone(step.end)
        }
    }

    override suspend fun writeAvailable(
        buffer: ReadBuffer,
        deadline: Duration,
    ): WriteResult = throw UnsupportedOperationException("the fake core writes through PeerSees")

    override suspend fun close() = Unit

    override fun written(
        bytes: ReadBuffer,
        fin: Boolean,
    ) {
        did += EndpointDid.Wrote(List(bytes.remaining()) { bytes.readByte().toInt() and 0xFF }, fin)
    }

    override fun finished() {
        did += EndpointDid.Finished
    }

    override fun reset(code: Long) {
        did += EndpointDid.Reset(code)
    }

    override fun stopped(code: Long) {
        did += EndpointDid.Stopped(code)
        // QUIC drops what it holds for a stream that is stopped, and the read waiting meets the stop.
        val now = held
        if (now != null) {
            now.clear()
            script.close()
        }
    }

    private fun buffer(bytes: List<Int>): ReadBuffer {
        val buffer = FixtureBuffers.allocate((bytes.size.coerceAtLeast(1)).bytes)
        for (b in bytes) buffer.writeByte(b.toByte())
        buffer.resetForRead()
        return buffer
    }
}

/** A QUIC varint (RFC 9000 §16) of [value], shortest form. */
internal fun varint(value: Long): List<Int> =
    when {
        value < 0x40 -> listOf(value.toInt())
        value < 0x4000 -> listOf(0x40 or (value shr 8).toInt(), (value and 0xFF).toInt())
        value < 0x40000000 -> listOf(0x80 or (value shr 24).toInt()) + (2 downTo 0).map { ((value shr (8 * it)) and 0xFF).toInt() }
        else -> listOf(0xC0 or (value shr 56).toInt()) + (6 downTo 0).map { ((value shr (8 * it)) and 0xFF).toInt() }
    }

/** An HTTP/3 DATA frame carrying [payload]. */
internal fun dataFrame(payload: List<Int>): List<Int> = listOf(0x00) + varint(payload.size.toLong()) + payload

/** A capsule of [type] and [value]. */
internal fun capsule(
    type: Long,
    value: List<Int>,
): List<Int> = varint(type) + varint(value.size.toLong()) + value

/** WT_CLOSE_SESSION of [code] and the raw reason bytes [reason]. */
internal fun closeCapsule(
    code: Long,
    reason: List<Int> = emptyList(),
): List<Int> = capsule(0x2843, (3 downTo 0).map { ((code shr (8 * it)) and 0xFF).toInt() } + reason)

internal fun utf8(text: String): List<Int> = text.encodeToByteArray().map { it.toInt() and 0xFF }

/** WT_DRAIN_SESSION. */
internal val drainCapsule: List<Int> = capsule(0x78ae, emptyList())

/** A session engine running on a scripted CONNECT stream, as a test drives it. */
internal class RunningSession(
    val peer: ConnectStreamPeer,
    val stream: FakeStream,
    val table: WebTransportSessions,
    val session: WebTransportSessionCore,
    /** The session's buffer pool and its exact count of buffers out. */
    val counted: CountedPool,
    /** The control the session's block was given. */
    val control: CompletableDeferred<WebTransportSessionControl>,
    /** What [WebTransportSessionCore.run] returned. */
    val end: Deferred<WebTransportSessionEnd>,
)

/** Admits a session on CONNECT stream 0 and runs it, its block [block] (by default, waiting for the end). */
internal fun TestScope.runSession(
    peer: ConnectStreamPeer = ConnectStreamPeer(),
    /** The session's buffer pool, the library's default sizing, over a factory that counts what is out. */
    counted: CountedPool = CountedPool(),
    block: suspend (WebTransportSessionControl) -> Unit = { it.awaitEnd() },
): RunningSession {
    countedPool(counted)
    val table = testSessions()
    val session = (table.admit(QuicStreamId(0)) as SessionAdmit.Admitted).session
    val stream = FakeStream(0, peer)
    val control = CompletableDeferred<WebTransportSessionControl>()
    val end =
        async {
            session.run(RawStream.Both(stream.send, stream.receive), counted.pool, TransportConfig.Default.leaked()) {
                control.complete(it)
                block(it)
            }
        }
    return RunningSession(peer, stream, table, session, counted, control, end)
}
