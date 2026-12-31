@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managedMemoryAccess
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.tcp.linux.SSL_ERROR_NONE
import com.ditchoom.tcp.linux.SSL_ERROR_WANT_CERTIFICATE_VERIFY
import com.ditchoom.tcp.linux.SSL_ERROR_WANT_READ
import com.ditchoom.tcp.linux.SSL_ERROR_ZERO_RETURN
import com.ditchoom.tcp.linux.ditchoom_tls_attach
import com.ditchoom.tcp.linux.ditchoom_tls_goodbye
import com.ditchoom.tcp.linux.ditchoom_tls_handshake
import com.ditchoom.tcp.linux.ditchoom_tls_left
import com.ditchoom.tcp.linux.ditchoom_tls_made
import com.ditchoom.tcp.linux.ditchoom_tls_open
import com.ditchoom.tcp.linux.ditchoom_tls_owed
import com.ditchoom.tcp.linux.ditchoom_tls_seal
import com.ditchoom.tcp.linux.ditchoom_tls_take_owed
import com.ditchoom.tcp.linux.ditchoom_tls_why
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TlsSetupStep
import com.ditchoom.transport.TransportException
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.toLong
import kotlinx.cinterop.usePinned

/** Where one step of TLS stopped. */
internal enum class TlsStep {
    /** The handshake is done; or a room was filled, and there may be more without more arriving. */
    Done,

    /** It used up what arrived and needs more. */
    NeedsBytes,

    /** A client's handshake is held at the server's certificate, until [LinuxTlsEnd.Client.settle] was told what to make of it. */
    HoldsForAVerdict,

    /** The peer said that it sends nothing more. */
    PeerFinished,

    /** The connection cannot go on: why is on this thread's error queue until the next call of the library. */
    Failed,
}

/**
 * The TLS library as steps over memory: ciphertext in and plaintext out, and back. No socket, no wait and no object made: what moves the
 * bytes is [LinuxTlsRecords]. One call at a time, and what a step says is asked before the next one.
 *
 * The price is one copy more of each record's ciphertext, between the lent memory and the library's own, than a library that calls the socket
 * has. The gain is fewer calls to the socket, one for all the records at hand; in bulk the two come out the same.
 *
 * Every step moves the positions of its buffers past what it read and wrote. What it has to send and finds no room for is kept in the library's
 * memory until a step with room, in order ([owes]), so a record is never half sealed when a step returns.
 */
internal class LinuxTlsSteps(
    private val end: LinuxTlsEnd,
) {
    init {
        val server =
            when (end) {
                is LinuxTlsEnd.Client -> 0
                is LinuxTlsEnd.Server -> 1
            }
        if (ditchoom_tls_attach(end.ssl, server) != 1) throw TransportException(TlsFault.SetupFailed(TlsSetupStep.SocketAttach))
    }

    /** Whether something to send waits for a step with room. */
    val owes: Boolean get() = ditchoom_tls_owed(end.ssl) > 0

    /** The handshake over what [arrived], what it has to send into [out]. */
    fun handshake(
        arrived: ReadBuffer,
        out: PlatformBuffer,
    ): TlsStep {
        val length = arrived.remaining()
        val done =
            arrived.lent { from ->
                out.lent { into -> ditchoom_tls_handshake(end.ssl, from, length, into, out.remaining()) }
            }
        arrived.position(arrived.limit() - ditchoom_tls_left(end.ssl))
        made(out)
        return if (done == 1) TlsStep.Done else stopped()
    }

    /** Opens the records that [arrived] into [plain]. What was opened before a record that ended the reads is there also when this answers so. */
    fun open(
        arrived: ReadBuffer,
        plain: PlatformBuffer,
    ): TlsStep {
        val length = arrived.remaining()
        val opened =
            arrived.lent { from ->
                plain.lent { into -> ditchoom_tls_open(end.ssl, from, length, into, plain.remaining()) }
            }
        arrived.position(arrived.limit() - ditchoom_tls_left(end.ssl))
        plain.position(plain.position() + opened)
        return stopped()
    }

    /**
     * Seals up to [length] bytes of [message] from index [at] (its position stays) into whole records in [out]: how many, 0 when [out] has no
     * room for one more, or [REFUSED].
     */
    fun seal(
        message: ReadBuffer,
        at: Int,
        length: Int,
        out: PlatformBuffer,
    ): Int {
        val sealed =
            message.lentAt(at) { from ->
                out.lent { into -> ditchoom_tls_seal(end.ssl, from, length, into, out.remaining()) }
            }
        made(out)
        return if (ditchoom_tls_why(end.ssl) == SSL_ERROR_NONE) sealed else REFUSED
    }

    /** Seals our close_notify into [out], once. */
    fun goodbye(out: PlatformBuffer): TlsStep {
        val said = out.lent { into -> ditchoom_tls_goodbye(end.ssl, into, out.remaining()) }
        made(out)
        return if (said == 1) TlsStep.Done else TlsStep.Failed
    }

    /** Puts what waits to be sent into [out]. */
    fun takeOwed(out: PlatformBuffer) {
        out.lent { into -> ditchoom_tls_take_owed(end.ssl, into, out.remaining()) }
        made(out)
    }

    /** The library's word for why the last step stopped. */
    val why: Int get() = ditchoom_tls_why(end.ssl)

    private fun made(out: PlatformBuffer) = out.position(out.position() + ditchoom_tls_made(end.ssl))

    private fun stopped(): TlsStep =
        when (why) {
            SSL_ERROR_NONE -> TlsStep.Done
            SSL_ERROR_WANT_READ -> TlsStep.NeedsBytes
            SSL_ERROR_WANT_CERTIFICATE_VERIFY -> TlsStep.HoldsForAVerdict
            SSL_ERROR_ZERO_RETURN -> TlsStep.PeerFinished
            else -> TlsStep.Failed
        }

    companion object {
        /** [seal]'s answer when the library seals nothing more. */
        const val REFUSED = -1
    }
}

private inline fun <T> ReadBuffer.lent(call: (address: Long) -> T): T = lentAt(position(), call)

/** [call] with the address of this buffer's byte [at], which holds for the call: memory that is neither native nor an array is refused. */
private inline fun <T> ReadBuffer.lentAt(
    at: Int,
    call: (address: Long) -> T,
): T {
    if (at == limit()) return call(0L)
    val native = nativeMemoryAccess
    if (native != null) return call(native.nativeAddress + at)
    val managed = managedMemoryAccess ?: throw TransportException(IoFault.BufferNotAddressable)
    return managed.backingArray.usePinned { call(it.addressOf(managed.arrayOffset + at).toLong()) }
}
