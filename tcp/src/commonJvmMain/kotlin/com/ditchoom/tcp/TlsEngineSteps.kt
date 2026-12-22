package com.ditchoom.tcp

import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportException
import java.nio.ByteBuffer
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLEngineResult.HandshakeStatus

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
}

/**
 * The only place that opens records with [engine] or runs its tasks. A call that consumed and produced nothing is never
 * repeated as it was: it ends the pass, or fails with a typed error. Each step below keeps that rule itself, so a loop
 * around one always moves on.
 */
internal class TlsEngineSteps(
    private val engine: SSLEngine,
) {
    /**
     * Opens every record of [ciphertext] into [plaintext], on a connection whose handshake is over. At least one engine
     * call, even with no ciphertext left: after a full [plaintext], Conscrypt has consumed the record and holds the plaintext
     * that did not fit, and only an unwrap hands it over.
     *
     * A new handshake the peer begins on the open connection is not taken up: a renegotiation (TLS 1.2), or a message
     * TLS 1.3 does not have there. JSSE shows one as a task to run, Conscrypt by opening nothing more until its own
     * ClientHello is sent. A KeyUpdate shows as something to send too, but the engine goes on opening; so after such an
     * answer it is asked once more, with ciphertext or without.
     */
    fun openRecords(
        ciphertext: ByteBuffer,
        plaintext: ByteBuffer,
    ): Opened {
        while (true) {
            val result = engine.unwrap(ciphertext, plaintext)
            when (result.status) {
                SSLEngineResult.Status.BUFFER_OVERFLOW -> {
                    // No room though nothing is in it: a record of a size TLS does not allow, larger than the room the engine names.
                    if (plaintext.position() == 0) throw TransportException(recordTooLarge)
                    return Opened.MoreAfterThis
                }
                SSLEngineResult.Status.BUFFER_UNDERFLOW -> return Opened.PartOfRecord
                SSLEngineResult.Status.CLOSED -> return Opened.PeerClosed
                SSLEngineResult.Status.OK -> {
                    val asks = result.handshakeStatus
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
     * One call of the handshake over [ciphertext]. [Opened.Taken] always changed something: bytes were taken, or what the
     * engine asks for next.
     */
    fun openHandshakeRecord(
        ciphertext: ByteBuffer,
        plaintext: ByteBuffer,
    ): Opened {
        val result = engine.unwrap(ciphertext, plaintext)
        return when (result.status) {
            SSLEngineResult.Status.BUFFER_OVERFLOW -> Opened.MoreAfterThis
            SSLEngineResult.Status.BUFFER_UNDERFLOW -> Opened.PartOfRecord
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

    private fun SSLEngineResult.movedNothing(): Boolean = bytesConsumed() == 0 && bytesProduced() == 0

    private fun noProgress(
        step: String,
        asks: HandshakeStatus,
    ) = PlatformDetail.Text("The TLS engine made no progress ($step, $asks)")

    private companion object {
        val newHandshakeRefused = TlsFault.Platform(PlatformDetail.Text("The peer began a new handshake on an open connection"))
        val recordTooLarge = TlsFault.Platform(PlatformDetail.Text("A TLS record larger than TLS allows"))
    }
}
