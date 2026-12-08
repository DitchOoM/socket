@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic

import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * How many bytes the whole process lets its QUIC connections queue for sending: bytes the application wrote that quiche
 * has not taken yet, summed over every connection. It is a budget for memory, not a rate.
 *
 * Until the connections together hold half of it, nothing changes: every stream queues up to 64 KiB, as before.
 * Past half, the connections with the most queued are held to less, falling to 16 KiB a connection (not a stream) as
 * the total fills; a send that does not fit waits for room like any other, and nothing is dropped. A connection that
 * is stuck behind its peer never holds the others back.
 *
 * ```kotlin
 * setQuicSendMemory(QuicSendMemory.mebibytes(64))
 * ```
 */
class QuicSendMemory private constructor(
    internal val bytes: Long,
) {
    companion object {
        /** 256 MiB; 32 MiB on Android, iOS and other mobile platforms. */
        val Default = QuicSendMemory(0L)

        /** [count] MiB, at least 1. */
        fun mebibytes(count: Int): QuicSendMemory {
            require(count >= 1) { "a QUIC send memory is at least 1 MiB, not $count" }
            return QuicSendMemory(count.toLong() shl 20)
        }
    }
}

/**
 * Sets the process-wide [QuicSendMemory]. It takes effect at once for connections that look at it afterwards: each
 * connection looks when its own queue has moved by 16 KiB, and on every move while it is held back, so a connection
 * that is idle sees it at its next send. Bytes already queued are never dropped; a smaller limit only holds later sends.
 */
fun setQuicSendMemory(memory: QuicSendMemory) = chosen.store(memory.bytes)

/** The bytes in force: what [setQuicSendMemory] chose, else the platform's default. */
@InternalQuicApi
fun quicSendMemoryBytes(): Long = chosen.load().let { if (it == 0L) platformDefault() else it }

private fun platformDefault(): Long = if (isMobilePlatform) MOBILE_DEFAULT else DEFAULT

private val chosen = AtomicLong(0L)

private const val DEFAULT = 256L shl 20
private const val MOBILE_DEFAULT = 32L shl 20

/** Whether this is a phone or a tablet, where the default is smaller. */
internal expect val isMobilePlatform: Boolean
