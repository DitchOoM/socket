package com.ditchoom.tcp

import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.peerClosed
import java.nio.ByteBuffer
import java.nio.ReadOnlyBufferException
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.SSLException

/** Where a pass of the engine over ciphertext stopped. */
internal enum class Opened {
    /** The engine took what it was given and asks for nothing more of it. */
    Taken,

    /** What was opened so far (never nothing) is to be handed over; the same ciphertext, or the engine itself, holds more. */
    MoreAfterThis,

    /** The rest of a record has not arrived. */
    PartOfRecord,

    /** The peer's direction is over. */
    PeerClosed,

    /** The ciphertext begins with a record longer than any may be, or than the room the engine names: nothing more is opened. */
    TooLong,

    /** The engine holds as many unsent answers to the peer's KeyUpdates as it may ([OwedAnswers]): the same ciphertext holds more, once they left. */
    AnswersOwed,
}

/**
 * What [call], one call of an engine, answers. An exception of the engine's own that is no `SSLException` is a failure of the TLS stack
 * and ends the connection as one: it is no bug of the code that called it. What it says of the arguments it was given is one, and stays as
 * it is: those come from here.
 */
internal inline fun engineCall(call: () -> SSLEngineResult): SSLEngineResult =
    try {
        call()
    } catch (ours: ReadOnlyBufferException) {
        throw ours
    } catch (ours: IllegalArgumentException) {
        throw ours
    } catch (e: RuntimeException) {
        throw TransportException(TlsFault.Platform(PlatformDetail.Text("The TLS engine threw $e")), e)
    }

/**
 * The only place that opens records with [engine] or runs its tasks. A call that consumed and produced nothing is never
 * repeated as it was: it ends the pass, or fails with a typed error. Each step below keeps that rule itself, so a loop
 * around one always moves on.
 */
internal class TlsEngineSteps(
    private val engine: SSLEngine,
    /** The answers to the peer's KeyUpdates that the engine holds: counted here, a request at a time. */
    private val owed: OwedAnswers = OwedAnswers(),
) {
    /** The peer's records that carried no application data (a KeyUpdate, a ticket, an empty record) since it last sent some. Touched by the one reader. */
    private var withoutData = 0

    /**
     * Whether the engine holds as many unsent answers as it may and the peer's last record was application data: the read waits
     * for them to leave. Records that are not data are no reason to wait: they have a count of their own ([MAX_WITHOUT_DATA]), which is
     * applied where they are read, whatever answers are owed from before them.
     */
    fun mustWaitForAnswers(): Boolean = owed.isFull() && withoutData == 0

    /**
     * [HandshakeStatus.NEED_WRAP] when a record of the last [openRecords] left the engine with something to send (a KeyUpdate that asks
     * for ours), whatever its status says after the call. Touched by the one reader.
     */
    var asked: HandshakeStatus = HandshakeStatus.NOT_HANDSHAKING
        private set

    /**
     * Opens every record of [ciphertext] into [plaintext], on a connection whose handshake is over. At least one engine
     * call, even with no ciphertext left: after a full [plaintext], Conscrypt has consumed the record and holds the plaintext
     * that did not fit, and only an unwrap hands it over.
     *
     * A new handshake the peer begins on the open connection is not taken up: a renegotiation (TLS 1.2), or a message
     * TLS 1.3 does not have there. JSSE shows one as a task to run, Conscrypt by opening nothing more until its own
     * ClientHello is sent. A KeyUpdate shows as something to send too, but the engine goes on opening; so after such an
     * answer it is asked once more, with ciphertext or without.
     *
     * CLOSED is the peer's end only when the engine calls its inbound done: Conscrypt answers CLOSED to every unwrap from our own
     * close_notify on, while it opens the peer's records as before.
     */
    fun openRecords(
        ciphertext: ByteBuffer,
        plaintext: ByteBuffer,
    ): Opened {
        asked = HandshakeStatus.NOT_HANDSHAKING
        while (true) {
            if (withoutData > MAX_WITHOUT_DATA) {
                // The records before them are the caller's first: the next pass comes back here with none.
                if (plaintext.position() > 0) return Opened.MoreAfterThis
                throw TransportException(noDataLimit)
            }
            if (mustWaitForAnswers()) return Opened.AnswersOwed
            val result = engineCall { engine.unwrap(ciphertext, plaintext) }
            when (result.status) {
                SSLEngineResult.Status.BUFFER_OVERFLOW -> {
                    // No room though nothing is in it: a record of a size TLS does not allow, larger than the room the engine names.
                    return if (plaintext.position() > 0) Opened.MoreAfterThis else Opened.TooLong
                }
                SSLEngineResult.Status.BUFFER_UNDERFLOW -> {
                    if (!ciphertext.beginsTooLong(MAX_CIPHERTEXT)) return Opened.PartOfRecord
                    // The records before it are the caller's first: the next pass comes back here with none.
                    return if (plaintext.position() > 0) Opened.MoreAfterThis else Opened.TooLong
                }
                SSLEngineResult.Status.CLOSED, SSLEngineResult.Status.OK -> {
                    if (result.status == SSLEngineResult.Status.CLOSED && engine.isInboundDone) return Opened.PeerClosed
                    val asks = result.handshakeStatus
                    if (asks == HandshakeStatus.NEED_WRAP) asked = asks
                    count(result)
                    if (asks == HandshakeStatus.NEED_TASK || (asks == HandshakeStatus.NEED_WRAP && result.movedNothing())) {
                        // The records before it are the caller's first: the next pass comes back here with none.
                        if (plaintext.position() > 0) return Opened.MoreAfterThis
                        throw TransportException(newHandshakeRefused)
                    }
                    if (!ciphertext.hasRemaining() && asks != HandshakeStatus.NEED_WRAP) return Opened.Taken
                    if (result.movedNothing()) throw TransportException(TlsFault.Platform(noProgress("unwrap", asks)))
                }
            }
        }
    }

    /**
     * Counts the record [result] took. The JDK says NEED_WRAP at every record while an answer is unsent, so only a record that
     * opened no application data can be another request; it says FINISHED for a message that asks for nothing, and NOT_HANDSHAKING for an empty
     * record.
     */
    private fun count(result: SSLEngineResult) {
        when {
            result.bytesProduced() > 0 -> withoutData = 0
            result.bytesConsumed() == 0 -> Unit
            result.handshakeStatus == HandshakeStatus.NEED_WRAP -> {
                withoutData++
                owed.asked()
            }
            else -> withoutData++
        }
    }

    /**
     * One call of the handshake over [ciphertext]. [Opened.Taken] always changed something: bytes were taken, or what the
     * engine asks for next. [room] is the most a record with its header may be: what the engine names as a packet's size, and what the
     * caller's buffer holds.
     */
    fun openHandshakeRecord(
        ciphertext: ByteBuffer,
        plaintext: ByteBuffer,
        room: Int,
    ): Opened {
        val isRecord = !ciphertext.hasRemaining() || ciphertext.get(ciphertext.position()) in RECORD_TYPES
        val result =
            try {
                engineCall { engine.unwrap(ciphertext, plaintext) }
            } catch (e: SSLException) {
                if (isRecord || !engine.useClientMode) throw e
                // Not a TLS record: a login page or a proxy that answers in plain HTTP, say. It presented no certificate, so it is not the server.
                throw TransportException(TransportFailure.Tls.ServerCertificateRejected(PeerCertificateRejection.NoPeerCertificate), e)
            }
        return when (result.status) {
            SSLEngineResult.Status.BUFFER_OVERFLOW -> Opened.MoreAfterThis
            SSLEngineResult.Status.BUFFER_UNDERFLOW ->
                if (ciphertext.beginsTooLong(room - RECORD_HEADER)) Opened.TooLong else Opened.PartOfRecord
            SSLEngineResult.Status.CLOSED -> Opened.PeerClosed
            SSLEngineResult.Status.OK ->
                when (val next = result.handshakeStatus) {
                    HandshakeStatus.NEED_TASK,
                    HandshakeStatus.NEED_WRAP,
                    HandshakeStatus.FINISHED,
                    HandshakeStatus.NOT_HANDSHAKING,
                    -> Opened.Taken
                    else -> if (result.movedNothing()) throw handshakeStuck("unwrap", next) else Opened.Taken
                }
        }
    }

    /**
     * Asks an engine that wants the peer's next flight whether it is still in the handshake, and throws its failure when it is not.
     * Conscrypt of Android 10 keeps a failure that made an alert to itself: the call that met it answers OK, the wrap that hands the alert
     * out answers OK, and the status is NEED_UNWRAP from then on. Only the next call throws. A wait on the peer in between is a wait for
     * nothing: the peer was told the handshake is over. An engine that goes on answers that it has no ciphertext.
     */
    fun failsBeforeTheWait(nothing: ByteBuffer) {
        if (engine.handshakeStatus == HandshakeStatus.NEED_UNWRAP) engineCall { engine.unwrap(nothing, nothing) }
    }

    /** Runs every task the engine has ready. It asked for one, so having none is a failure. Blocks: only where blocking is allowed. */
    fun runTasks() {
        var task = engine.delegatedTask ?: throw handshakeStuck("task", HandshakeStatus.NEED_TASK)
        while (true) {
            task.run()
            task = engine.delegatedTask ?: return
        }
    }

    /** The failure of a wrap that sealed nothing though plaintext, or the engine's own message, was left to seal. */
    fun sealedNothing(): TransportException =
        TransportException(
            when (val asks = engine.handshakeStatus) {
                // An open connection's engine seals whatever it is given, unless a new handshake is under way.
                HandshakeStatus.NEED_TASK, HandshakeStatus.NEED_UNWRAP -> newHandshakeRefused
                else -> TlsFault.Platform(noProgress("wrap", asks))
            },
        )

    /** The failure of a handshake [step] that left the engine asking for the same ([asks]) again. */
    fun handshakeStuck(
        step: String,
        asks: HandshakeStatus,
    ): TransportException = TransportException(TlsFault.HandshakeFailed(noProgress(step, asks)))

    /** The peer ended its direction in the middle of the handshake: a close_notify or any close before the handshake settled. */
    fun handshakeClosedByPeer(): TransportException = TransportException(TlsFault.HandshakeFailed(peerClosed))

    /** The failure of an open connection whose peer sent a record that is [Opened.TooLong]. */
    fun recordTooLarge(): TransportException = TransportException(recordTooLarge)

    /** A handshake record the engine could not fit the room it was given: a record larger than the handshake allows. */
    fun handshakeRecordTooLarge(): TransportException = TransportException(TlsFault.HandshakeFailed(handshakeRecordTooLarge))

    private fun SSLEngineResult.movedNothing(): Boolean = bytesConsumed() == 0 && bytesProduced() == 0

    private fun noProgress(
        step: String,
        asks: HandshakeStatus,
    ) = PlatformDetail.Text("The TLS engine made no progress ($step, $asks)")

    internal companion object {
        /**
         * How many KeyUpdates, tickets and empty records in a row, with no application data between them, a peer may send: one limit for
         * every engine. A peer rekeys because of the data it sent (RFC 8446 section 5.5: 2^24.5 records for AES-GCM), and hides the length of
         * its data with empty records among it, so neither is near. The number is BoringSSL's (`kMaxKeyUpdates`, `kMaxEmptyRecords`), which
         * Conscrypt keeps itself.
         *
         * The count resets on the peer's application data only; nothing of ours resets it, however much we write: on a connection that
         * only uploads (the peer sends no application data) the count runs over the whole connection.
         */
        const val MAX_WITHOUT_DATA = 32

        /**
         * The longest a record's ciphertext may be: 2^14 + 2048 (RFC 5246 section 6.2.3). TLS 1.3 allows 2^14 + 256 (RFC 8446 section 5.2),
         * which its engines hold it to once they have the record. An engine that waits for the rest of a longer one (Conscrypt always, JSSE in
         * the handshake) is not waited with: the first five bytes say it.
         */
        const val MAX_CIPHERTEXT = (1 shl 14) + 2048

        /** Content type, version and length (RFC 8446 section 5.1). */
        private const val RECORD_HEADER = 5
        private const val VERSION_AT = 1
        private const val LENGTH_AT = 3

        /** Whether the record this begins with says it has more than [most] bytes after its header; not for bytes that are no TLS record. */
        private fun ByteBuffer.beginsTooLong(most: Int): Boolean {
            if (remaining() < RECORD_HEADER) return false
            val at = position()
            if (get(at) !in RECORD_TYPES || get(at + VERSION_AT).toInt() != TLS_MAJOR) return false
            val length = ((get(at + LENGTH_AT).toInt() and 0xff) shl 8) or (get(at + LENGTH_AT + 1).toInt() and 0xff)
            return length > most
        }

        /** The first byte of every record's version, SSL 3.0 to TLS 1.3. */
        private const val TLS_MAJOR = 3

        /** The first byte of every TLS record (RFC 8446 section 5.1): change_cipher_spec, alert, handshake, application_data. */
        private val RECORD_TYPES = 20..23

        private val noDataLimit =
            TlsFault.Platform(
                PlatformDetail.Text("The peer sent record after record with no data in them (KeyUpdate, tickets, empty records)"),
            )
        private val newHandshakeRefused = TlsFault.Platform(PlatformDetail.Text("The peer began a new handshake on an open connection"))
        private val recordTooLarge = TlsFault.Platform(PlatformDetail.Text("A TLS record larger than TLS allows"))
        private val handshakeRecordTooLarge = PlatformDetail.Text("A TLS handshake record larger than TLS allows")
    }
}
