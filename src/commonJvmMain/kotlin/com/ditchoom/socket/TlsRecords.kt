package com.ditchoom.socket

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.ReadBuffer.Companion.EMPTY_BUFFER
import com.ditchoom.buffer.flow.BytesWritten
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.unwrapFully
import kotlinx.coroutines.sync.Mutex
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import kotlin.time.Duration

/**
 * The TLS record layer over [engine]: seals the caller's bytes into records and sends them, and reads and opens the
 * peer's.
 *
 * Records are sealed and sent through one [SealingLane] ([writes]). The engine numbers each record as it seals it, and
 * the peer opens records in that order, so a record sent ahead of one sealed before it fails the peer's MAC check
 * (`bad_record_mac`) and the peer closes the connection. A write's records also stay together, as a plain write's
 * bytes do. One reader at a time reads and opens ([readOrder]): a record arrives in pieces, and a second reader would
 * take the middle of one.
 */
internal class TlsRecords(
    private val engine: SSLEngine,
    private val rawRead: suspend (BaseJvmBuffer, Duration) -> Int,
    private val rawWrite: suspend (BaseJvmBuffer, Duration) -> Int,
    private val bufferFactory: BufferFactory,
) {
    /** The holder of the lane seals a queued writer's work here. */
    private val sealer =
        RecordSealer { sealing, plainText, timeout ->
            when (sealing) {
                Sealing.Write -> sealWrite(plainText, timeout)
                Sealing.Handshake -> sendRecord(plainText, timeout).plaintextConsumed.count
                Sealing.CloseNotify -> sealCloseNotify(timeout)
            }
        }
    private val writes = SealingLane(sealer)
    private val readOrder = Mutex()

    /** Ciphertext read but not opened yet; touched only under [readOrder]. */
    private var overflowEncryptedReadBuffer: BaseJvmBuffer? = null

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
        // The lane's holder path spelled out here, not through SealingLane.submit: one suspend frame per write, not three.
        if (!writes.tryHold()) return BytesWritten(writes.queued(Sealing.Write, plainText, timeout))
        var plaintextConsumed = 0
        try {
            // sealWrite's loop, written out: inlined, its marker would ride in this frame (16 B a write).
            while (plainText.hasRemaining()) {
                val record = sendRecord(plainText, timeout)
                plaintextConsumed += record.plaintextConsumed.count
                if (record.ciphertextSent.count == 0) break
            }
        } catch (e: Throwable) {
            writes.passOn(null)
            throw e
        }
        if (writes.finishTurn()) writes.serve()
        return BytesWritten(plaintextConsumed)
    }

    /** A handshake message the engine has to send (it asked to wrap): sealed from no plaintext. */
    suspend fun sendHandshake(timeout: Duration) {
        writes.submit(Sealing.Handshake, emptyPlainText(), timeout)
    }

    /** Ends our direction: seals close_notify after every record already sealed, and sends it. [unwrap] goes on until the peer's. */
    suspend fun sendCloseNotify(timeout: Duration) {
        writes.submit(Sealing.CloseNotify, emptyPlainText(), timeout)
    }

    private suspend fun sealWrite(
        plainText: BaseJvmBuffer,
        timeout: Duration,
    ): Int {
        var plaintextConsumed = 0
        while (plainText.hasRemaining()) {
            val record = sendRecord(plainText, timeout)
            plaintextConsumed += record.plaintextConsumed.count
            if (record.ciphertextSent.count == 0) break
        }
        return plaintextConsumed
    }

    private suspend fun sealCloseNotify(timeout: Duration): Int {
        engine.closeOutbound()
        val empty = emptyPlainText()
        while (!engine.isOutboundDone) {
            if (sendRecord(empty, timeout).ciphertextSent.count == 0) break
        }
        return 0
    }

    /**
     * Seals at most one TLS record from [plainText] (none for a handshake message) and writes all of
     * its ciphertext through [rawWrite]. Only by the holder of [writes].
     */
    private suspend fun sendRecord(
        plainText: BaseJvmBuffer,
        timeout: Duration,
    ): SentRecord {
        val encrypted = allocateBuffer(engine.session.packetBufferSize)
        try {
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
            encrypted.resetForRead()
            while (encrypted.hasRemaining()) {
                rawWrite(encrypted, timeout)
            }
            return SentRecord(
                plaintextConsumed = BytesWritten(result.bytesConsumed()),
                ciphertextSent = BytesWritten(result.bytesProduced()),
            )
        } finally {
            encrypted.freeIfNeeded()
        }
    }

    /**
     * Ciphertext read past the end of the handshake: [unwrap] opens it before reading more. Called once, by the
     * handshake, before any reader exists. Kept in a buffer that fits a whole record after it, as [unwrap]'s do.
     */
    fun readAhead(ciphertext: BaseJvmBuffer) {
        val kept = allocateBuffer(maxOf(engine.session.packetBufferSize, ciphertext.remaining()))
        kept.byteBuffer.put(ciphertext.byteBuffer)
        kept.resetForRead()
        overflowEncryptedReadBuffer = kept
    }

    /** The next application data the peer sent, or [EMPTY_BUFFER] at the end of its stream. */
    suspend fun unwrap(timeout: Duration): ReadBuffer {
        // One frame, locked by hand: a helper under withLock cost every read a second suspend frame (about 80 B).
        readOrder.lock()
        try {
            val plainTextReadBuffer = allocateBuffer(engine.session.applicationBufferSize)
            // Loop until we produce application data. TLS 1.3 may send post-handshake
            // messages (e.g. NewSessionTicket) that unwrap to 0 application bytes.
            // We must retry rather than returning empty, which callers treat as EOF.
            while (true) {
                val encryptedReadBuffer =
                    overflowEncryptedReadBuffer
                        ?: allocateBuffer(engine.session.packetBufferSize).also {
                            val bytesRead = rawRead(it, timeout)
                            if (bytesRead < 1) {
                                return EMPTY_BUFFER
                            }
                            it.resetForRead()
                        }
                // At least one engine call per pass, even with no ciphertext left: after BUFFER_OVERFLOW, Conscrypt has
                // consumed the record and holds the plaintext that did not fit, and only an unwrap hands it over.
                do {
                    val result =
                        try {
                            engine.unwrap(encryptedReadBuffer.byteBuffer, plainTextReadBuffer.byteBuffer)
                        } catch (e: javax.net.ssl.SSLHandshakeException) {
                            throw SSLHandshakeFailedException(e.message ?: "TLS handshake failed", e)
                        } catch (e: javax.net.ssl.SSLException) {
                            throw SSLProtocolException(e.message ?: "TLS unwrap error", e)
                        }
                    when (checkNotNull(result.status)) {
                        SSLEngineResult.Status.BUFFER_OVERFLOW -> {
                            overflowEncryptedReadBuffer = encryptedReadBuffer
                            return slicePlainText(plainTextReadBuffer)
                        }
                        SSLEngineResult.Status.BUFFER_UNDERFLOW -> {
                            encryptedReadBuffer.byteBuffer.compactCompat()
                            val bytesRead = rawRead(encryptedReadBuffer, timeout)
                            encryptedReadBuffer.resetForRead()
                            if (bytesRead < 1) {
                                // The stream ended inside a record: what was opened is the last of it.
                                overflowEncryptedReadBuffer = null
                                return if (plainTextReadBuffer.position() > 0) slicePlainText(plainTextReadBuffer) else EMPTY_BUFFER
                            }
                            overflowEncryptedReadBuffer = encryptedReadBuffer
                        }
                        SSLEngineResult.Status.OK -> {
                            overflowEncryptedReadBuffer = null
                        }
                        SSLEngineResult.Status.CLOSED -> {
                            overflowEncryptedReadBuffer = null
                            return slicePlainText(plainTextReadBuffer)
                        }
                    }
                } while (encryptedReadBuffer.hasRemaining())
                // If we produced application data, return it
                if (plainTextReadBuffer.position() > 0) {
                    return slicePlainText(plainTextReadBuffer)
                }
                // No application data produced (e.g. TLS 1.3 NewSessionTicket) — read more
            }
        } finally {
            readOrder.unlock()
        }
    }

    /** One TLS record: the caller's bytes it sealed, and the encrypted bytes it put on the wire. */
    private class SentRecord(
        val plaintextConsumed: BytesWritten,
        val ciphertextSent: BytesWritten,
    )

    private fun allocateBuffer(size: Int): BaseJvmBuffer = bufferFactory.allocate(size).unwrapFully() as BaseJvmBuffer

    private fun slicePlainText(plainText: BaseJvmBuffer): PlatformBuffer {
        plainText.resetForRead()
        return plainText.slice()
    }
}

internal fun emptyPlainText(): BaseJvmBuffer = EMPTY_BUFFER.unwrapFully() as BaseJvmBuffer
