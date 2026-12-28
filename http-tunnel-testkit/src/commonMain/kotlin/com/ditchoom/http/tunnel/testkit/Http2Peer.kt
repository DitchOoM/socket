@file:OptIn(com.ditchoom.io.InternalIoApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package com.ditchoom.http.tunnel.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.io.BidiStream
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.MemoryStream
import com.ditchoom.io.testkit.MemoryStreamCode
import com.ditchoom.io.testkit.memoryStreamPair
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Value
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * An HTTP/2 server on a [ScriptedLink] (RFC 9113 and RFC 8441): its SETTINGS go out at once, with SETTINGS_ENABLE_CONNECT_PROTOCOL
 * when [connect] is [ConnectSetting.Advertised] (RFC 8441 section 3); it acknowledges the client's SETTINGS, answers the first request stream (RFC 8441
 * section 4: 200 opens the tunnel) and then carries the stream's DATA both ways, END_STREAM as each side's finish and RST_STREAM as
 * a reset. Header blocks are not decoded: the client's HPACK is checked by `:http2`'s own tests, and the request the peer reports is
 * the stream id and the flags of its HEADERS.
 */
public class Http2Peer(
    private val link: ScriptedLink,
    private val scope: CoroutineScope,
    connect: ConnectSetting = ConnectSetting.Advertised,
    private val window: PeerWindow = PeerWindow.Default,
) : TunnelPeer {
    override var request: String = ""
        private set

    private var streamId = 0
    private val clientReset = AtomicReference<ClientReset>(ClientReset.None)
    private val tunnel = CompletableDeferred<MemoryStream>()
    private val pending = Frames()

    init {
        // The server's preface: SETTINGS, with the extended CONNECT parameter when it enables the method, and the initial stream window
        // when the test sets one (RFC 9113 section 6.5.2).
        val connectParameter = if (connect === ConnectSetting.Advertised) 1 else 0
        val windowParameter = if (window is PeerWindow.Initial) 1 else 0
        val parameters = BufferFactory.managed().allocate((6 * (connectParameter + windowParameter)).bytes)
        if (connect === ConnectSetting.Advertised) {
            parameters.writeShort(SETTINGS_ENABLE_CONNECT_PROTOCOL.toShort())
            parameters.writeInt(1)
        }
        if (window is PeerWindow.Initial) {
            parameters.writeShort(SETTINGS_INITIAL_WINDOW_SIZE.toShort())
            parameters.writeInt(window.bytes)
        }
        parameters.resetForRead()
        link.peerSends(frame(SETTINGS, 0, 0, parameters))
    }

    /**
     * Opens the client's send windows by [increment] bytes, on the stream and on the connection (WINDOW_UPDATE, RFC 9113 section
     * 6.9). Call after [accept]; a peer with a [PeerWindow.Initial] of the test's own lets the client send past it only by this call. One with
     * the default window gives back what it took once that is half the window, as servers do: credit in smaller parts makes the client
     * send smaller and smaller frames.
     */
    public fun grant(increment: Int) {
        val payload = BufferFactory.managed().allocate(4.bytes)
        payload.writeInt(increment)
        payload.resetForRead()
        link.peerSends(frame(WINDOW_UPDATE, 0, streamId, payload))
        val connection = BufferFactory.managed().allocate(4.bytes)
        connection.writeInt(increment)
        connection.resetForRead()
        link.peerSends(frame(WINDOW_UPDATE, 0, 0, connection))
    }

    // Octets taken from the client that its windows were not told of yet.
    private var owedCredit = 0

    private fun giveBack(taken: Int) {
        owedCredit += taken
        if (owedCredit < HALF_WINDOW) return
        grant(owedCredit)
        owedCredit = 0
    }

    // Reads client frames until its first request stream's HEADERS, acknowledging SETTINGS on the way.
    private suspend fun readRequest() {
        while (streamId == 0) {
            val next = nextFrame()
            if (next is Frames.Next.Frame) {
                val f = next.frame
                if (f.type == SETTINGS && f.flags and ACK == 0) link.peerSends(frame(SETTINGS, ACK, 0))
                if (f.type == HEADERS) {
                    streamId = f.stream
                    request = "HEADERS stream=${f.stream} flags=${f.flags} endStream=${f.flags and END_STREAM != 0}"
                }
            } else {
                return
            }
        }
    }

    private suspend fun nextFrame(): Frames.Next {
        while (true) {
            val parsed = pending.next()
            if (parsed is Frames.Next.Frame) return parsed
            val taken = link.clientWrites.receiveCatching()
            if (taken.isClosed) return Frames.Next.Short
            when (val step = taken.getOrThrow()) {
                is ScriptedLink.Written.Bytes -> pending.add(step.bytes)
                ScriptedLink.Written.Finished, ScriptedLink.Written.Aborted -> return Frames.Next.Short
            }
        }
    }

    override suspend fun accept(): BidiStream {
        readRequest()
        // :status 200 is the static table's index 8 (RFC 7541 Appendix A): 0x88.
        link.peerSends(frame(HEADERS, END_HEADERS, streamId, status200))
        val (ours, theirs) = memoryStreamPair()
        tunnel.complete(ours)
        scope.launch { intoTunnel(ours) }
        scope.launch { outOfTunnel(ours) }
        return theirs
    }

    // The client's DATA, into the server's end of the tunnel.
    private suspend fun intoTunnel(ours: MemoryStream) {
        while (true) {
            val next = nextFrame()
            if (next !is Frames.Next.Frame) return
            val f = next.frame
            when {
                f.type == SETTINGS && f.flags and ACK == 0 -> link.peerSends(frame(SETTINGS, ACK, 0))
                f.type == DATA && f.stream == streamId -> {
                    val taken = f.payload.remaining()
                    if (taken > 0) {
                        ours.write(f.payload)
                        if (window === PeerWindow.Default) giveBack(taken)
                    }
                    if (f.flags and END_STREAM != 0) ours.closeWrite()
                }
                // RFC 9113 section 6.4: the client's RST_STREAM is its abrupt end of both directions.
                f.type == RST_STREAM && f.stream == streamId -> {
                    val code = f.payload.getInt(f.payload.position()).toLong()
                    clientReset.store(ClientReset.Seen(code))
                    ours.reset(MemoryStreamCode(code))
                }
            }
        }
    }

    // What the server writes into the tunnel: DATA, then END_STREAM; a reset is RST_STREAM.
    private suspend fun outOfTunnel(ours: MemoryStream) {
        val end =
            ours.readEach {
                val text = readString()
                link.peerSends(frame(DATA, 0, streamId, text))
            }
        if (end === End.PeerFinished) {
            link.peerSends(frame(DATA, END_STREAM, streamId))
        }
    }

    override suspend fun refuse(status: Int) {
        readRequest()
        // :status with the static table's name (index 8), a literal value of three digits, then END_STREAM.
        link.peerSends(frame(HEADERS, END_HEADERS or END_STREAM, streamId, statusLiteral(status)))
    }

    override fun reset() {
        link.peerSends(frame(RST_STREAM, 0, streamId, CANCEL_CODE))
        if (tunnel.isCompleted) tunnel.getCompleted().reset(MemoryStreamCode(CANCEL))
    }

    /** Whether the client reset the tunnel's stream (RFC 9113 section 6.4), and with which error code. */
    public fun clientReset(): ClientReset = clientReset.load()

    override fun lose() = link.peerLoses(LossKind.Other)

    private companion object {
        const val SETTINGS_ENABLE_CONNECT_PROTOCOL = 0x8
        const val SETTINGS_INITIAL_WINDOW_SIZE = 0x4
        const val CANCEL = 0x8L

        /** Half of the protocol's window of 65,535 octets (RFC 9113 section 6.9.2). */
        const val HALF_WINDOW = 32_768
        val CANCEL_CODE: ReadBuffer
            get() =
                BufferFactory.managed().allocate(4.bytes).also {
                    it.writeInt(CANCEL.toInt())
                    it.resetForRead()
                }
    }
}

private const val DATA = 0x0
private const val HEADERS = 0x1
private const val RST_STREAM = 0x3
private const val SETTINGS = 0x4
private const val WINDOW_UPDATE = 0x8
private const val ACK = 0x1
private const val END_STREAM = 0x1
private const val END_HEADERS = 0x4

/** One frame as it came off the wire: its [payload] is a view of its own bytes. */
internal class H2Frame(
    val type: Int,
    val flags: Int,
    val stream: Int,
    val payload: ReadBuffer,
)

/** The bytes the client wrote, kept until a whole frame is there. */
internal class Frames {
    sealed interface Next {
        class Frame(
            val frame: H2Frame,
        ) : Next

        /** No whole frame yet (or the link ended). */
        object Short : Next
    }

    private var held: PlatformBuffer = BufferFactory.managed().allocate(INITIAL.bytes)
    private var prefaceSkipped = false

    fun add(bytes: ReadBuffer) {
        val need = held.position() + bytes.remaining()
        if (need > held.capacity) {
            val bigger = BufferFactory.managed().allocate(maxOf(need, held.capacity * 2).bytes)
            held.resetForRead()
            bigger.write(held)
            held = bigger
        }
        held.write(bytes)
    }

    fun next(): Next {
        val used = held.position()
        held.setLimit(used)
        held.position(0)
        try {
            if (!prefaceSkipped) {
                if (used < PREFACE) return Next.Short
                held.position(PREFACE)
                prefaceSkipped = true
            }
            val from = held.position()
            if (used - from < HEADER) return Next.Short.also { held.position(from) }
            val length =
                (held.get(from).toInt() and 0xFF shl 16) or (held.get(from + 1).toInt() and 0xFF shl 8) or
                    (held.get(from + 2).toInt() and 0xFF)
            if (used - from < HEADER + length) return Next.Short.also { held.position(from) }
            val type = held.get(from + 3).toInt() and 0xFF
            val flags = held.get(from + 4).toInt() and 0xFF
            val stream = held.getInt(from + 5) and 0x7FFF_FFFF
            val payload = BufferFactory.managed().allocate(maxOf(length, 1).bytes)
            held.position(from + HEADER)
            val limit = held.limit()
            held.setLimit(from + HEADER + length)
            payload.write(held)
            held.setLimit(limit)
            payload.resetForRead()
            held.position(from + HEADER + length)
            return Next.Frame(H2Frame(type, flags, stream, payload))
        } finally {
            // Whatever was consumed goes; what is left stays at the front, positioned to be appended to.
            val consumed = held.position()
            val rest = PlatformBufferCopy.rest(held, consumed, used)
            held = rest
        }
    }

    private companion object {
        const val INITIAL = 4096
        const val HEADER = 9
        const val PREFACE = 24
    }
}

private object PlatformBufferCopy {
    /** A buffer holding [from, to) of [source], positioned after it, ready to be appended to. */
    fun rest(
        source: PlatformBuffer,
        from: Int,
        to: Int,
    ): PlatformBuffer {
        val copy = BufferFactory.managed().allocate(maxOf(source.capacity, 1).bytes)
        source.position(from)
        source.setLimit(to)
        copy.write(source)
        return copy
    }
}

private fun frame(
    type: Int,
    flags: Int,
    stream: Int,
): ReadBuffer = frame(type, flags, stream, ReadBuffer.EMPTY_BUFFER)

private fun frame(
    type: Int,
    flags: Int,
    stream: Int,
    payload: ReadBuffer,
): ReadBuffer {
    val n = payload.remaining()
    val out = BufferFactory.managed().allocate((9 + n).bytes)
    out.writeByte((n ushr 16).toByte())
    out.writeByte((n ushr 8).toByte())
    out.writeByte(n.toByte())
    out.writeByte(type.toByte())
    out.writeByte(flags.toByte())
    out.writeInt(stream)
    out.write(payload)
    out.resetForRead()
    return out
}

private fun frame(
    type: Int,
    flags: Int,
    stream: Int,
    text: String,
): ReadBuffer {
    val body = BufferFactory.managed().allocate((text.length * 3 + 1).bytes)
    body.writeText(text)
    body.resetForRead()
    return frame(type, flags, stream, body)
}

private fun setting(
    id: Int,
    value: Int,
): ReadBuffer {
    val out = BufferFactory.managed().allocate(6.bytes)
    out.writeShort(id.toShort())
    out.writeInt(value)
    out.resetForRead()
    return out
}

private val status200: ReadBuffer
    get() =
        BufferFactory.managed().allocate(1.bytes).also {
            it.writeByte(0x88.toByte())
            it.resetForRead()
        }

private fun statusLiteral(status: Int): ReadBuffer {
    val text = status.toString()
    val out = BufferFactory.managed().allocate((2 + text.length).bytes)
    out.writeByte(0x08)
    out.writeByte(text.length.toByte())
    for (c in text) out.writeByte(c.code.toByte())
    out.resetForRead()
    return out
}

/** Whether the scripted HTTP/2 server's SETTINGS carry SETTINGS_ENABLE_CONNECT_PROTOCOL (RFC 8441 section 3). */
public sealed interface ConnectSetting {
    /** SETTINGS_ENABLE_CONNECT_PROTOCOL = 1: extended CONNECT is allowed. */
    public data object Advertised : ConnectSetting

    /** The parameter is absent: extended CONNECT is not allowed. */
    public data object Withheld : ConnectSetting
}

/** The initial flow-control window the scripted HTTP/2 server's SETTINGS give the client's streams (RFC 9113 section 6.5.2). */
public sealed interface PeerWindow {
    /** SETTINGS_INITIAL_WINDOW_SIZE is not sent: the protocol's 65,535 octets apply. */
    public data object Default : PeerWindow

    /** SETTINGS_INITIAL_WINDOW_SIZE = [bytes]: a tiny window holds a writer back until [Http2Peer.grant]. */
    @Value
    public class Initial(
        public val bytes: Int,
    ) : PeerWindow
}

/** Whether the client sent RST_STREAM for the tunnel's stream. */
public sealed interface ClientReset {
    /** No RST_STREAM came. */
    public data object None : ClientReset

    /** RST_STREAM came with the error [code] (RFC 9113 section 7: 8 is CANCEL). */
    @Value
    public class Seen(
        public val code: Long,
    ) : ClientReset
}
