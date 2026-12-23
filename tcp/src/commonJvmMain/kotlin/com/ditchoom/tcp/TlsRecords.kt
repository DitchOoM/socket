package com.ditchoom.tcp

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.ReadBuffer.Companion.EMPTY_BUFFER
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.isPooledChunk
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.io.BytesWritten
import com.ditchoom.tcp.internal.seat.Whose
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.GoodbyeOutcome
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import kotlin.time.Duration

/**
 * The TLS record layer over [engine]: seals the caller's bytes into records and sends them, and reads and opens the
 * peer's.
 *
 * One writer at a time seals AND sends ([writeOrder]). The engine numbers each record as it seals it, and the peer
 * opens records in that order, so a record sent ahead of one sealed before it fails the peer's MAC check
 * (`bad_record_mac`) and the peer closes the connection. A write's records also stay together, as a plain write's
 * bytes do. One reader at a time reads and opens ([readOrder]): a record arrives in pieces, and a second reader would
 * take the middle of one.
 */
internal class TlsRecords(
    private val engine: SSLEngine,
    private val rawRead: suspend (CiphertextRoom, Duration) -> Int,
    private val rawWrite: suspend (BaseJvmBuffer, Duration) -> Int,
    private val bufferFactory: BufferFactory,
    /**
     * Where a lent read's plaintext goes ([Whose.Librarys]): a pooled chunk with no handle, the scoped read's until its
     * block is done, then back here through [giveBack]. A fresh 16 KiB buffer per read was 2.8 MB allocated a MiB on
     * Android, and a fifth of its CPU there.
     */
    private val plaintexts: ReadBufferSource,
    /**
     * Room for the ciphertext one read takes: [TcpConfig]'s read size (64 KiB), never less than a record. Several
     * records a read, so a pass opens them all and hands their plaintext over at once: a record-sized buffer cost a read,
     * a pass and a pump hand-off per 16 KiB.
     */
    private val ciphertextBytes: Int,
    /**
     * Where the bytes of a record that has not all arrived wait, and only those bytes: a pool whose smallest buffer is a
     * record's size, not [plaintexts]' 64 KiB. An idle connection holds nothing, and one mid-record holds the part it has.
     */
    private val partials: ReadBufferSource = plaintexts,
) : CiphertextRoom {
    private val steps = TlsEngineSteps(engine)
    private val writeOrder = Mutex()
    private val readOrder = Mutex()

    /**
     * The buffer a read is opening ciphertext in, from [plaintexts], only while [unwrap] has bytes to open: taken when the
     * bytes arrive ([room]) and settled ([settle]) when the read is done, so a connection waiting for its peer holds none.
     * Touched only under [readOrder].
     */
    private var working: PlatformBuffer? = null

    /**
     * Ciphertext read but not opened yet that no read is working on, in read mode; none when every byte read was opened.
     * After [NextPass.Open] it is a [plaintexts] buffer (whole records may be left in it); after [NextPass.Read] it is only
     * the part of a record that has not all arrived, in a [partials] buffer of that size. Touched only under [readOrder].
     */
    private var held: PlatformBuffer? = null

    /**
     * Whether our direction is still whole: a record that failed (sealing or sending one, a write cut half way or cancelled
     * mid-record, or opening the peer's) makes it [Outbound.Cut], and a close_notify after it would make the cut look like a
     * normal end.
     */
    @Volatile
    private var outbound: Outbound = Outbound.Whole

    /** Whether the connection is closed, so nothing more is kept: what a read in flight holds goes back when it ends. */
    @Volatile
    private var life: Life = Life.Open

    /** What [unwrap]'s next pass starts with; touched only under [readOrder]. */
    private var nextPass = NextPass.Read

    /** Whether reading failed for good; touched only under [readOrder]. */
    private var inbound: Inbound = Inbound.Open

    /**
     * Encrypts every remaining byte of [plainText] and sends the resulting TLS records, returning the
     * PLAINTEXT bytes consumed — the count the `ByteSink.write` contract reports, since callers resume
     * from the cursor advance. The ciphertext each record adds is drained to the wire by [sendRecord]
     * and never surfaces in the count. A record that produces no ciphertext means the engine cannot
     * make progress, so the write returns the partial count for the caller to resume or report.
     */
    suspend fun wrap(
        plainText: BaseJvmBuffer,
        timeout: Duration,
    ): BytesWritten {
        // lock/unlock by hand, not withLock: its inlined locals would ride in this frame across every send, 16 B a write.
        writeOrder.lock()
        try {
            var plaintextConsumed = 0
            while (plainText.hasRemaining()) {
                val record = sendRecord(plainText, timeout)
                plaintextConsumed += record.plaintextConsumed.count
                if (record.ciphertextSent.count == 0) break
            }
            // Nothing sealed and plaintext left: the engine will not seal any more. Returning the empty count would have a caller
            // that writes until the buffer is empty spin on it for ever. With the outbound done this is a closed write side: our
            // close_notify went out (closeWrite or a goodbye), so our direction is over.
            if (plaintextConsumed == 0 && plainText.hasRemaining()) {
                throw if (engine.isOutboundDone) TransportException(ClosedFault.WriteFinished) else steps.sealedNothing()
            }
            return BytesWritten(plaintextConsumed)
        } catch (e: Throwable) {
            outbound = Outbound.Cut
            throw e
        } finally {
            writeOrder.unlock()
        }
    }

    /**
     * What the engine has to send (it asked to wrap), sealed from no plaintext: every record of the flight it has ready,
     * together in one buffer and one write (a server's ServerHello through Finished was one write a record, each a trip
     * through the socket's loop and a packet).
     */
    suspend fun sendHandshake(timeout: Duration) {
        writeOrder.withLock {
            // Its own and freed here, not lent: a server answering a thousand handshakes at once would each hold a pooled
            // chunk (64 KiB) for the length of its flight, past what the pool keeps. What the factory made is what is freed,
            // never the storage under it: a factory that counts or hands out by hand sees that free.
            val flight = bufferFactory.allocate((engine.session.packetBufferSize * FLIGHT_RECORDS).bytes)
            try {
                val sealed = storage(flight)
                val empty = emptyPlainText()
                val packet = engine.session.packetBufferSize
                do {
                    val produced = seal(empty, sealed).bytesProduced()
                } while (produced > 0 &&
                    engine.handshakeStatus == SSLEngineResult.HandshakeStatus.NEED_WRAP &&
                    sealed.byteBuffer.remaining() >= packet
                )
                sealed.resetForRead()
                if (!sealed.hasRemaining() && engine.handshakeStatus == SSLEngineResult.HandshakeStatus.NEED_WRAP) {
                    throw steps.handshakeStuck("wrap", SSLEngineResult.HandshakeStatus.NEED_WRAP)
                }
                while (sealed.hasRemaining()) rawWrite(sealed, timeout)
            } finally {
                flight.freeNativeMemory()
            }
        }
    }

    /** One engine wrap of [plainText] into [encrypted] (write mode), failures typed and statuses checked. */
    private fun seal(
        plainText: BaseJvmBuffer,
        encrypted: BaseJvmBuffer,
    ): SSLEngineResult {
        val result =
            try {
                engine.wrap(plainText.byteBuffer, encrypted.byteBuffer)
            } catch (e: javax.net.ssl.SSLHandshakeException) {
                throw TransportException(TlsFault.HandshakeFailed(PlatformDetail.of(e.message)), e)
            } catch (e: javax.net.ssl.SSLException) {
                throw TransportException(TlsFault.Platform(PlatformDetail.of(e.message)), e)
            }
        when (checkNotNull(result.status)) {
            SSLEngineResult.Status.BUFFER_UNDERFLOW ->
                throw IllegalStateException("SSL Engine Buffer Underflow - wrap")
            SSLEngineResult.Status.BUFFER_OVERFLOW ->
                throw IllegalStateException("SSL Engine Buffer Overflow - wrap")
            SSLEngineResult.Status.CLOSED,
            SSLEngineResult.Status.OK,
            -> Unit
        }
        return result
    }

    /**
     * Our goodbye at a close: close_notify after every record already sealed (a write under way finishes first), or why none.
     * Nothing is sent after a failed record. Only a cancellation is thrown: the caller's limit.
     */
    suspend fun sayGoodbye(): GoodbyeOutcome =
        writeOrder.withLock {
            if (outbound === Outbound.Cut) return GoodbyeOutcome.Cut
            try {
                sealCloseNotify(Duration.INFINITE)
            } catch (e: CancellationException) {
                outbound = Outbound.Cut
                throw e
            } catch (_: Throwable) {
                outbound = Outbound.Cut
                GoodbyeOutcome.PeerGone
            }
        }

    /** Ends our direction: seals close_notify after every record already sealed, and sends it. [unwrap] goes on until the peer's. */
    suspend fun sendCloseNotify(timeout: Duration) {
        writeOrder.withLock { sealCloseNotify(timeout) }
    }

    /**
     * Seals and sends what the engine still has, close_notify last; whether anything was left to send. Only under [writeOrder].
     *
     * `isOutboundDone` alone does not say that close_notify left the engine: Conscrypt on Android 9 and 10 answers true as soon as
     * the alert is made, while the engine still holds it, and drops an answer to the peer's own close_notify when it is told to
     * close after it. So an engine that calls itself done is not told again, and is always asked once for what it holds.
     */
    private suspend fun sealCloseNotify(timeout: Duration): GoodbyeOutcome {
        if (!engine.isOutboundDone) engine.closeOutbound()
        val empty = emptyPlainText()
        var outcome: GoodbyeOutcome = GoodbyeOutcome.AlreadySent
        do {
            val sealed = sendRecord(empty, timeout).ciphertextSent.count
            if (sealed > 0) outcome = GoodbyeOutcome.Sent
            if (sealed == 0 && !engine.isOutboundDone) throw steps.sealedNothing()
        } while (!engine.isOutboundDone)
        return outcome
    }

    /**
     * Seals at most one TLS record from [plainText] (none for a handshake message) and writes all of
     * its ciphertext through [rawWrite]. Only under [writeOrder].
     */
    private suspend fun sendRecord(
        plainText: BaseJvmBuffer,
        timeout: Duration,
    ): SentRecord {
        // Borrowed from the pool the reads use, not allocated: a fresh zero-filled 16 KiB native segment per record was a
        // tenth of an echo's CPU on each end, and no connection holds one between writes.
        // The lease goes back, never the unwrapped storage it names (a pooled run is a wrapper over its storage). Only the lease
        // is kept across the write's suspension, the storage is named again where it is used: a second local live across a
        // suspension is a second field in the continuation of every send (8 B a send).
        val lease = plaintexts.takeRaw(engine.session.packetBufferSize.bytes)
        (lease.unwrapFully() as BaseJvmBuffer).resetForWrite()
        try {
            val result = seal(plainText, lease.unwrapFully() as BaseJvmBuffer)
            (lease.unwrapFully() as BaseJvmBuffer).resetForRead()
            while ((lease.unwrapFully() as BaseJvmBuffer).hasRemaining()) {
                rawWrite(lease.unwrapFully() as BaseJvmBuffer, timeout)
            }
            return SentRecord(
                plaintextConsumed = BytesWritten(result.bytesConsumed()),
                ciphertextSent = BytesWritten(result.bytesProduced()),
            )
        } finally {
            plaintexts.giveBackRaw(lease)
        }
    }

    /**
     * Ciphertext read past the end of the handshake: [unwrap] opens it before reading more. Called once, by the
     * handshake, before any reader exists.
     */
    fun readAhead(ciphertext: BaseJvmBuffer) {
        if (!ciphertext.hasRemaining()) return
        val lease = plaintexts.takeRaw(maxOf(ciphertext.remaining(), readRoom()).bytes)
        val kept = storage(lease)
        kept.resetForWrite()
        kept.write(ciphertext)
        kept.resetForRead()
        held = lease
        nextPass = NextPass.Open
    }

    /** The room a read puts the ciphertext it takes in: called by [rawRead] once bytes have arrived, never before. */
    override fun room(): BaseJvmBuffer {
        val lease = plaintexts.takeRaw(readRoom().bytes)
        working = lease
        val into = storage(lease)
        into.resetForWrite()
        // The part of a record that came before: the rest of it comes next. It stays owned (held) until it is copied, so a copy
        // that fails leaves it to the close, never lost.
        held?.let { partial ->
            into.write(storage(partial))
            held = null
            partials.giveBackRaw(partial)
        }
        return into
    }

    /**
     * Ends a read's hold on [working]: nothing left in it goes back to the pool; what is left stays in [held], whole
     * records when the engine still has plaintext to hand over ([NextPass.Open]), else only the part of a record that
     * has not all arrived, moved to a buffer that size.
     */
    private fun settle() {
        val lease = working ?: return
        working = null
        val buffer = storage(lease)
        if (!buffer.hasRemaining() || life === Life.Closed || inbound is Inbound.Failed || engine.isInboundDone) {
            plaintexts.giveBackRaw(lease)
            return
        }
        if (nextPass == NextPass.Open) {
            held = lease
            return
        }
        val partial = partials.takeRaw(buffer.remaining().bytes)
        val kept = storage(partial)
        kept.resetForWrite()
        kept.write(buffer)
        kept.resetForRead()
        plaintexts.giveBackRaw(lease)
        held = partial
    }

    /**
     * The connection closed: what is kept goes back to the pool, now, or by the read in flight when it ends (its last act,
     * under [readOrder]). Either one gives it back, never both: only the holder of [readOrder] touches it.
     */
    fun release() {
        life = Life.Closed
        if (!readOrder.tryLock()) return
        try {
            giveBackHeld()
        } finally {
            readOrder.unlock()
        }
    }

    /** What waits in [held] goes back to the pool it came from. Only under [readOrder]. */
    private fun giveBackHeld() {
        val lease = held ?: return
        held = null
        (if (nextPass == NextPass.Open) plaintexts else partials).giveBackRaw(lease)
    }

    /**
     * The next application data the peer sent, or [EMPTY_BUFFER] after its close_notify. A stream that ends without one
     * fails with [SocketClosedException.EndUnconfirmed] once what came before was returned, and so does every read after.
     * For [Whose.Librarys] the bytes are a pooled chunk lent to a scoped read, which hands it to [giveBack] when its block
     * is done; for [Whose.Callers] (the owned read) a pooled one with a handle, which its caller frees back to the pool,
     * as a plain owned read's ([com.ditchoom.tcp.internal.seat.PlainChunks]).
     */
    suspend fun unwrap(
        timeout: Duration,
        whose: Whose,
    ): ReadBuffer {
        // One frame, locked by hand: a helper under withLock cost every read a second suspend frame (about 80 B).
        readOrder.lock()
        try {
            // Before the engine is asked: one that failed calls its inbound done too.
            when (val state = inbound) {
                is Inbound.Failed -> throw state.why
                Inbound.Open -> Unit
            }
            // The peer's close_notify was opened: it sends nothing more, and may keep the connection open waiting for ours.
            if (engine.isInboundDone) return EMPTY_BUFFER
            // Loop until we produce application data. TLS 1.3 may send post-handshake
            // messages (e.g. NewSessionTicket) that unwrap to 0 application bytes.
            // We must retry rather than returning empty, which callers treat as EOF.
            while (true) {
                when (nextPass) {
                    NextPass.Read -> {
                        // What the last pass left is the part of a record, kept small; the read waits holding only that,
                        // and takes its room ([room]) when the bytes are there.
                        settle()
                        readInto(timeout)
                    }
                    NextPass.Open -> {
                        nextPass = NextPass.Read
                        working = held
                        held = null
                    }
                }
                val opened = open(whose)
                if (opened != null) return opened
            }
        } finally {
            settle()
            // A close that came while this read waited found the lock taken and left what is held to this read.
            if (life === Life.Closed) giveBackHeld()
            readOrder.unlock()
        }
    }

    /**
     * One pass of the engine over [working] (read mode; none is an empty one): the plaintext it opened, or null when it
     * opened none and needs more ciphertext (the part of a record, or a post-handshake message with no application bytes).
     * Reads nothing: the plaintext's buffer is taken here, and goes back at once when there is none.
     */
    private fun open(whose: Whose): ReadBuffer? {
        val ciphertext = working?.let { storage(it) } ?: emptyPlainText()
        val plain =
            when (whose) {
                Whose.Librarys -> plaintexts.takeRaw(engine.session.applicationBufferSize.bytes)
                Whose.Callers -> plaintexts.acquire(engine.session.applicationBufferSize.bytes)
            }
        val plainTextReadBuffer = plain.unwrapFully() as BaseJvmBuffer
        try {
            val opened =
                try {
                    steps.openRecords(ciphertext.byteBuffer, plainTextReadBuffer.byteBuffer)
                } catch (e: javax.net.ssl.SSLHandshakeException) {
                    outbound = Outbound.Cut
                    throw failed(TransportException(TlsFault.HandshakeFailed(PlatformDetail.of(e.message)), e))
                } catch (e: javax.net.ssl.SSLException) {
                    outbound = Outbound.Cut
                    throw failed(TransportException(TlsFault.Platform(PlatformDetail.of(e.message)), e))
                } catch (e: TransportException) {
                    outbound = Outbound.Cut
                    throw failed(e)
                }
            when (opened) {
                Opened.MoreAfterThis -> {
                    nextPass = NextPass.Open
                    return handOver(plain)
                }
                // Records the engine did not open (it stops at a close) are the next pass's, not a part of one.
                Opened.PeerClosed -> {
                    if (ciphertext.byteBuffer.hasRemaining()) nextPass = NextPass.Open
                    return handOver(plain)
                }
                // The rest of a record comes with the next read; what opened so far is the caller's now.
                Opened.PartOfRecord, Opened.Taken -> Unit
            }
            if (plainTextReadBuffer.position() > 0) return handOver(plain)
            giveBack(plain)
            return null
        } catch (e: Throwable) {
            giveBack(plain)
            throw e
        }
    }

    /**
     * Reads ciphertext into [working] (made by [room] once the bytes have arrived), and leaves it in read mode, whether or
     * not the read failed. Only while the peer's close_notify has not come, so the connection's end is a truncation.
     */
    private suspend inline fun readInto(timeout: Duration) {
        val read =
            try {
                rawRead(this, timeout)
            } catch (thrown: TransportException) {
                if (thrown.failure !is TransportFailure.Closed.EndOfStream) throw thrown
                throw failed(TransportException(TransportFailure.Closed.EndUnconfirmed))
            } finally {
                working?.let { storage(it).resetForRead() }
            }
        if (read < 1) throw failed(TransportException(TransportFailure.Closed.EndUnconfirmed))
    }

    /** [why], which every later read fails with as well. */
    private fun failed(why: TransportException): TransportException = why.also { inbound = Inbound.Failed(it) }

    /** Where [unwrap] starts a pass: reading when every byte read was opened, opening when the engine may hold more. */
    private enum class NextPass { Read, Open }

    /** Whether our direction is still whole ([outbound]). */
    private enum class Outbound { Whole, Cut }

    /** Whether the connection is still open to keep memory ([life]). */
    private enum class Life { Open, Closed }

    /** The peer's direction: open (or ended by its close_notify, which the engine knows), or failed. */
    private sealed interface Inbound {
        data object Open : Inbound

        class Failed(
            val why: TransportException,
        ) : Inbound
    }

    /** One TLS record: the caller's bytes it sealed, and the encrypted bytes it put on the wire. */
    private class SentRecord(
        val plaintextConsumed: BytesWritten,
        val ciphertextSent: BytesWritten,
    )

    /** What the connection's ciphertext buffer holds: [ciphertextBytes], or a whole record when that is more. */
    private fun readRoom(): Int = maxOf(engine.session.packetBufferSize, ciphertextBytes)

    /** The storage a lease from [plaintexts] or [partials] names: never what goes back to the pool, which is the lease. */
    private fun storage(lease: PlatformBuffer): BaseJvmBuffer = lease.unwrapFully() as BaseJvmBuffer

    /** [plain] in read mode; none at all when it holds nothing (the stream ended), [plain] then back in the pool. */
    private fun handOver(plain: PlatformBuffer): ReadBuffer {
        plain.resetForRead()
        if (plain.hasRemaining()) return plain
        giveBack(plain)
        return EMPTY_BUFFER
    }

    /**
     * A buffer [unwrap] returned, once its read is done with it, back to the pool: a lent chunk ([Whose.Librarys]) the next
     * lent read's, an owned one ([Whose.Callers], kept for the next read when its own was cancelled) freed through its
     * handle. Once for each.
     */
    @OptIn(InternalBufferApi::class) // buffer's own test for a pool handle: the wrapper-count test cannot tell one from a pooled run
    fun giveBack(bytes: ReadBuffer) {
        if (bytes === EMPTY_BUFFER) return
        val buffer = bytes as PlatformBuffer
        if (buffer.isPooledChunk()) buffer.freeNativeMemory() else plaintexts.giveBackRaw(buffer)
    }
}

/**
 * Where a read's ciphertext goes, asked for only when the bytes have arrived: a connection waiting for its peer holds no
 * buffer. A read calls [room] once, after it knows bytes are there, and reads into what it returns.
 */
internal interface CiphertextRoom {
    /** A buffer in write mode, holding the ciphertext kept from before; the read adds what arrived. */
    fun room(): BaseJvmBuffer
}

internal fun emptyPlainText(): BaseJvmBuffer = EMPTY_BUFFER.unwrapFully() as BaseJvmBuffer

/** The handshake flight [TlsRecords.sendHandshake] gathers is at most this many records long before it is written. */
private const val FLIGHT_RECORDS = 2
