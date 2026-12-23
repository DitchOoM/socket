package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.NativeMemoryAccess
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.DecodeException
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.io.writeFully
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.demux.loopbackV4
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.sched.SendRule
import com.ditchoom.quic.quiche.core.sched.sendRuleOfThisRuntime
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.time.MonotonicClock
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.update
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A message: an id and a text, the codec's two fields. */
internal data class Note(
    val id: Int,
    val text: String,
)

/**
 * Length-prefixed frames: a 4-byte count of the bytes after it, then the id and the UTF-8 text. An id of
 * [REJECTED_ID] is a value the decoder refuses.
 */
internal object NoteCodec : Codec<Note>, FrameDetector {
    override val wireSize: WireSize = WireSize.atLeast(ByteCount.ZERO)

    const val REJECTED_ID = -1
    const val HEADER = 4

    override fun encode(
        buffer: WriteBuffer,
        value: Note,
        context: EncodeContext,
    ) {
        val start = buffer.position()
        buffer.writeInt(0)
        buffer.writeInt(value.id)
        buffer.writeText(value.text)
        buffer[start] = (buffer.position() - start - HEADER)
    }

    override fun wireSize(
        value: Note,
        context: EncodeContext,
    ): WireSize = WireSize.atLeast(ByteCount.ZERO)

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): Note {
        val length = buffer.readInt()
        val id = buffer.readInt()
        if (id == REJECTED_ID) throw DecodeException("id", buffer.position(), "a usable id", "$id")
        return Note(id, buffer.readText(length - Int.SIZE_BYTES))
    }

    override fun frameSize(
        stream: StreamProcessor,
        baseOffset: Int,
    ): FrameSize =
        if (stream.available() <
            baseOffset + HEADER
        ) {
            FrameSize.NeedsMoreData
        } else {
            FrameSize.declared(0, (HEADER + stream.peekInt(baseOffset)).toLong())
        }
}

/** [note] as the bytes a peer's codec writes, in a buffer ready to read. */
internal fun frameOf(note: Note): PlatformBuffer {
    val size = HEADER_AND_ID + note.text.encodeToByteArray().size
    val buffer = BufferPool.io.allocate(size.bytes)
    NoteCodec.encode(buffer, note, EncodeContext.Empty)
    buffer.resetForRead()
    return buffer
}

/** A frame header that declares [declared] bytes after it, and nothing after. */
internal fun headerDeclaring(declared: Int): PlatformBuffer =
    BufferPool.io.allocate(NoteCodec.HEADER.bytes).also {
        it.writeInt(declared)
        it.resetForRead()
    }

private const val HEADER_AND_ID = NoteCodec.HEADER + Int.SIZE_BYTES

/**
 * A factory over native memory that counts exactly: [live] is the buffers it made that nobody has freed. A pool's own
 * statistics cannot say this, since a buffer too big to pool is never counted back in.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class TrackedFactory(
    private val hold: AllocationHold = AllocationHold.None,
) : BufferFactory {
    private val made = AtomicInt(0)
    private val freed = AtomicInt(0)

    fun live(): Int = made.load() - freed.load()

    /** Runs as a buffer goes back, on the thread that gives it. */
    var onFree: () -> Unit = {}

    override val allocatesNativeMemory: Boolean get() = BufferPool.io.allocatesNativeMemory

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer {
        hold.before(size.toIntClamped())
        made.fetchAndAdd(1)
        return CountedBuffer(BufferPool.io.allocate(size, byteOrder)) {
            freed.fetchAndAdd(1)
            onFree()
        }
    }

    override fun wrap(
        array: ByteArray,
        byteOrder: ByteOrder,
    ): PlatformBuffer = BufferPool.io.wrap(array, byteOrder)
}

/** What a [TrackedFactory] does on the thread that allocates, before it counts the buffer. */
@OptIn(ExperimentalAtomicApi::class)
internal sealed interface AllocationHold {
    fun before(size: Int)

    data object None : AllocationHold {
        override fun before(size: Int) = Unit
    }

    /**
     * Holds the thread allocating a buffer of [size] bytes until [release], at most [HELD_AT_MOST]: the allocation is
     * counted after whatever the test does meanwhile. Holding the loop thread is the point; it spins, as tests on every
     * platform must, and lets go on its own if the test never releases it.
     */
    class OfSize(
        private val size: Int,
    ) : AllocationHold {
        private val released = AtomicInt(0)

        override fun before(size: Int) {
            if (size != this.size) return
            val since =
                kotlin.time.TimeSource.Monotonic
                    .markNow()
            while (released.load() == 0 && since.elapsedNow() < HELD_AT_MOST) Unit
        }

        fun release() = released.store(1)
    }
}

private val HELD_AT_MOST = 5.seconds

/** A buffer that reports its first free to [onFree] and hands its memory address on, so quiche can use it in place. */
@OptIn(ExperimentalAtomicApi::class, InternalBufferApi::class)
private class CountedBuffer(
    private val inner: PlatformBuffer,
    private val onFree: () -> Unit,
) : PlatformBuffer by inner,
    NativeMemoryAccess,
    BufferWrapper {
    override fun wrapped(): PlatformBuffer = inner

    private val released = AtomicInt(0)

    override val nativeAddress: Long get() = inner.nativeMemoryAccess!!.nativeAddress
    override val nativeSize: Long get() = inner.nativeMemoryAccess!!.nativeSize

    override fun freeNativeMemory() {
        if (released.compareAndSet(0, 1)) {
            onFree()
            inner.freeNativeMemory()
        }
    }
}

/** Serves on a loopback port; [onConnection] runs for each connection the server accepts. */
@OptIn(ExperimentalAtomicApi::class)
internal suspend fun withCoreServer(
    config: ServerConfig = ServerConfig(),
    bind: PathKey = loopbackV4(),
    api: QuicheApi = platformQuicheApi(),
    options: QuicOptions = coreTestOptions,
    tls: QuicTlsConfig = platformTlsConfig(),
    wrapIo: (DatagramBatchIo) -> DatagramBatchIo = { it },
    sends: SendRule = sendRuleOfThisRuntime,
    factory: BufferFactory = leakedMemory(),
    stack: NetStack = testNetStack,
    clock: LoopClock = MonotonicClock,
    onConnection: suspend CoroutineScope.(CoreConnection) -> Unit,
    body: suspend CoroutineScope.(CoreServer) -> Unit,
) {
    val server =
        coreServe(
            mismatch = MismatchResponse.Fail,
            bind = bind,
            tls = tls,
            options = options,
            factory = factory,
            api = api,
            readPolicy = Deadline.Within(10.seconds),
            writePolicy = Deadline.Within(10.seconds),
            config = config,
            wrapIo = wrapIo,
            sends = sends,
            stack = stack,
            clock = clock,
        )
    val accepted = AtomicReference<List<CoreConnection>>(emptyList())
    try {
        coroutineScope {
            val serving =
                launch(Dispatchers.IO) {
                    try {
                        server.connections().collect { connection ->
                            accepted.update { it + connection }
                            launch {
                                try {
                                    onConnection(connection)
                                } catch (closed: QuicCloseException) {
                                    Unit
                                }
                            }
                        }
                    } catch (closed: QuicCloseException) {
                        Unit
                    }
                }
            body(server)
            serving.cancel()
        }
    } finally {
        // The application owns an accepted connection: what it still holds (unread stream bytes) goes back when it closes.
        accepted.load().forEach { it.closeWhenServed() }
        server.close()
    }
}

/** Waits up to [within] for [condition]; returns whether it held. */
internal suspend fun eventually(
    within: kotlin.time.Duration = 5.seconds,
    condition: () -> Boolean,
): Boolean {
    var waited = 0.milliseconds
    while (!condition()) {
        if (waited >= within) return false
        delay(10.milliseconds)
        waited += 10.milliseconds
    }
    return true
}

/** Suspends until [conn] has run every work handed to it before this call, so what that work frees is freed. */
internal suspend fun drained(conn: com.ditchoom.quic.quiche.core.conn.Conn) {
    val ran = kotlinx.coroutines.CompletableDeferred<Unit>()
    conn.submit(
        object : com.ditchoom.quic.quiche.core.conn.ConnWork() {
            override fun run(inside: com.ditchoom.quic.quiche.core.conn.Inside) {
                ran.complete(Unit)
            }

            override fun gone(end: com.ditchoom.quic.quiche.core.life.ConnEnd) {
                ran.complete(Unit)
            }
        },
        com.ditchoom.quic.quiche.core.conn.CallerPlace.HandToLoop,
    )
    ran.await()
}

/** Writes every byte of [buffer] in pieces of [piece] bytes on [stream]. */
internal suspend fun com.ditchoom.quic.quiche.QuicByteStream.writeInPieces(
    buffer: PlatformBuffer,
    piece: Int,
) {
    while (buffer.remaining() > 0) {
        val take = minOf(piece, buffer.remaining())
        val end = buffer.limit()
        buffer.setLimit(buffer.position() + take)
        writeFully(buffer, 10.seconds)
        buffer.setLimit(end)
    }
}
