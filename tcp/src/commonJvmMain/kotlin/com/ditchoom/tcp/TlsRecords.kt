package com.ditchoom.tcp

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.ReadBuffer.Companion.EMPTY_BUFFER
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.isPooledChunk
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.io.BytesWritten
import com.ditchoom.tcp.internal.seat.Whose
import com.ditchoom.transport.ReadBufferSource
import com.ditchoom.transport.SSLHandshakeFailedException
import com.ditchoom.transport.SSLProtocolException
import com.ditchoom.transport.SocketClosedException
import com.ditchoom.transport.SocketException
import com.ditchoom.transport.TransportConfig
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
    private val rawRead: suspend (BaseJvmBuffer, Duration) -> Int,
    private val rawWrite: suspend (BaseJvmBuffer, Duration) -> Int,
    private val bufferFactory: BufferFactory,
    /**
     * Where a lent read's plaintext goes ([Whose.Librarys]): a pooled chunk with no handle, the scoped read's until its
     * block is done, then back here through [giveBack]. A fresh 16 KiB buffer per read was 2.8 MB allocated a MiB on
     * Android, and a fifth of its CPU there.
     */
    private val plaintexts: ReadBufferSource,
    /**
     * Room for the ciphertext one read takes: [TransportConfig]'s read size (64 KiB), never less than a record. Several
     * records a read, so a pass opens them all and hands their plaintext over at once: a record-sized buffer cost a read,
     * a pass and a pump hand-off per 16 KiB.
     */
    private val ciphertextBytes: Int,
) {
    private val writeOrder = Mutex()
    private val readOrder = Mutex()

    /**
     * Ciphertext read but not opened yet, in read mode: one buffer for the connection's reads, sized for a whole record.
     * Touched only under [readOrder].
     */
    private var ciphertext: BaseJvmBuffer = allocateBuffer(readRoom()).also { it.byteBuffer.limit(0) }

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
            // Nothing sealed and plaintext left: the engine will not seal any more (its outbound is done). Returning the empty
            // count would have a caller that writes until the buffer is empty spin on it for ever; this is a closed write side.
            if (plaintextConsumed == 0 && plainText.hasRemaining() && engine.isOutboundDone) {
                throw SocketClosedException.General("TLS: the connection is closed for writing")
            }
            return BytesWritten(plaintextConsumed)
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
            // chunk (64 KiB) for the length of its flight, past what the pool keeps.
            val flight = allocateBuffer(engine.session.packetBufferSize * FLIGHT_RECORDS)
            try {
                val empty = emptyPlainText()
                val packet = engine.session.packetBufferSize
                do {
                    val produced = seal(empty, flight).bytesProduced()
                } while (produced > 0 &&
                    engine.handshakeStatus == SSLEngineResult.HandshakeStatus.NEED_WRAP &&
                    flight.byteBuffer.remaining() >= packet
                )
                flight.resetForRead()
                while (flight.hasRemaining()) rawWrite(flight, timeout)
            } finally {
                flight.freeIfNeeded()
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
                throw SSLHandshakeFailedException(e.message ?: "TLS handshake failed", e)
            } catch (e: javax.net.ssl.SSLException) {
                throw SSLProtocolException(e.message ?: "TLS wrap error", e)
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

    /** Ends our direction: seals close_notify after every record already sealed, and sends it. [unwrap] goes on until the peer's. */
    suspend fun sendCloseNotify(timeout: Duration) {
        writeOrder.withLock {
            engine.closeOutbound()
            val empty = emptyPlainText()
            while (!engine.isOutboundDone) {
                if (sendRecord(empty, timeout).ciphertextSent.count == 0) break
            }
        }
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
     * handshake, before any reader exists. Kept in a buffer that fits a whole record after it, as [unwrap]'s does.
     */
    fun readAhead(ciphertext: BaseJvmBuffer) {
        val kept = allocateBuffer(maxOf(readRoom(), ciphertext.remaining()))
        kept.write(ciphertext)
        kept.resetForRead()
        this.ciphertext = kept
        nextPass = NextPass.Open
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
            val plain =
                when (whose) {
                    Whose.Librarys -> plaintexts.takeRaw(engine.session.applicationBufferSize.bytes)
                    Whose.Callers -> plaintexts.acquire(engine.session.applicationBufferSize.bytes)
                }
            val plainTextReadBuffer = plain.unwrapFully() as BaseJvmBuffer
            try {
                // Loop until we produce application data. TLS 1.3 may send post-handshake
                // messages (e.g. NewSessionTicket) that unwrap to 0 application bytes.
                // We must retry rather than returning empty, which callers treat as EOF.
                while (true) {
                    when (nextPass) {
                        NextPass.Read ->
                            // Empty unless the last read ended partway into a record: then the rest of it comes next.
                            if (!ciphertext.byteBuffer.hasRemaining()) {
                                ciphertext.byteBuffer.clear()
                                readInto(ciphertext, timeout)
                            }
                        NextPass.Open -> nextPass = NextPass.Read
                    }
                    // At least one engine call per pass, even with no ciphertext left: after BUFFER_OVERFLOW, Conscrypt has
                    // consumed the record and holds the plaintext that did not fit, and only an unwrap hands it over.
                    do {
                        val result =
                            try {
                                engine.unwrap(ciphertext.byteBuffer, plainTextReadBuffer.byteBuffer)
                            } catch (e: javax.net.ssl.SSLHandshakeException) {
                                throw failed(SSLHandshakeFailedException(e.message ?: "TLS handshake failed", e))
                            } catch (e: javax.net.ssl.SSLException) {
                                throw failed(SSLProtocolException(e.message ?: "TLS unwrap error", e))
                            }
                        when (checkNotNull(result.status)) {
                            SSLEngineResult.Status.BUFFER_OVERFLOW -> {
                                nextPass = NextPass.Open
                                return handOver(plain)
                            }
                            SSLEngineResult.Status.BUFFER_UNDERFLOW -> {
                                // The caller's now: the wait for the rest of the next record may throw, and would lose it.
                                if (plainTextReadBuffer.position() > 0) return handOver(plain)
                                readInto(roomForRecord(), timeout)
                            }
                            SSLEngineResult.Status.OK -> Unit
                            SSLEngineResult.Status.CLOSED -> return handOver(plain)
                        }
                    } while (ciphertext.byteBuffer.hasRemaining())
                    // If we produced application data, return it
                    if (plainTextReadBuffer.position() > 0) {
                        return handOver(plain)
                    }
                    // No application data produced (e.g. TLS 1.3 NewSessionTicket) — read more
                }
            } catch (e: Throwable) {
                giveBack(plain)
                throw e
            }
        } finally {
            readOrder.unlock()
        }
    }

    /**
     * Reads into [into] (write mode) and leaves it in read mode, whether or not the read failed. Only while the peer's
     * close_notify has not come, so the connection's end is a truncation.
     */
    private suspend fun readInto(
        into: BaseJvmBuffer,
        timeout: Duration,
    ) {
        val read =
            try {
                rawRead(into, timeout)
            } catch (_: SocketClosedException.EndOfStream) {
                throw failed(SocketClosedException.EndUnconfirmed())
            } finally {
                into.resetForRead()
            }
        if (read < 1) throw failed(SocketClosedException.EndUnconfirmed())
    }

    /** [why], which every later read fails with as well. */
    private fun failed(why: SocketException): SocketException = why.also { inbound = Inbound.Failed(it) }

    /**
     * [ciphertext] in write mode after the incomplete record it holds, with room for the rest of that record: a larger
     * buffer only when the session's records outgrew it.
     */
    private fun roomForRecord(): BaseJvmBuffer {
        val held = ciphertext
        val needed = engine.session.packetBufferSize
        if (held.capacity >= needed) {
            held.compact()
            return ciphertext
        }
        val larger = allocateBuffer(needed)
        larger.write(held)
        ciphertext = larger
        return larger
    }

    /** Where [unwrap] starts a pass: reading when every byte read was opened, opening when the engine may hold more. */
    private enum class NextPass { Read, Open }

    /** The peer's direction: open (or ended by its close_notify, which the engine knows), or failed. */
    private sealed interface Inbound {
        data object Open : Inbound

        class Failed(
            val why: SocketException,
        ) : Inbound
    }

    /** One TLS record: the caller's bytes it sealed, and the encrypted bytes it put on the wire. */
    private class SentRecord(
        val plaintextConsumed: BytesWritten,
        val ciphertextSent: BytesWritten,
    )

    /** What the connection's ciphertext buffer holds: [ciphertextBytes], or a whole record when that is more. */
    private fun readRoom(): Int = maxOf(engine.session.packetBufferSize, ciphertextBytes)

    private fun allocateBuffer(size: Int): BaseJvmBuffer = connectionLong(bufferFactory).allocate(size.bytes).unwrapFully() as BaseJvmBuffer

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
 * The memory for a buffer that lives as long as its connection and is dropped, never returned: TLS's ciphertext room and its
 * handshake flight. A pool's buffers must be handed back (the pool is the memory's owner, so nothing reclaims one dropped), and
 * no teardown point is safe from a read still waiting on the buffer, so a pooled [factory] gives way to garbage-collected memory here.
 */
internal fun connectionLong(factory: BufferFactory): BufferFactory = if (factory is BufferPool) BufferFactory.Default else factory

internal fun emptyPlainText(): BaseJvmBuffer = EMPTY_BUFFER.unwrapFully() as BaseJvmBuffer

/** The handshake flight [TlsRecords.sendHandshake] gathers is at most this many records long before it is written. */
private const val FLIGHT_RECORDS = 2
