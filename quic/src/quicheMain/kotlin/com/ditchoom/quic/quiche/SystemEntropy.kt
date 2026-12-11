package com.ditchoom.quic.quiche

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.quic.QUIC_ISSUED_CONN_ID_LEN

/**
 * The platform's cryptographically secure random source, and the only one this endpoint draws connection ids,
 * stateless-reset tokens, address-token keys and nonces from: `SecureRandom` (the JDK's DRBG, or Conscrypt on
 * Android) on the JVM and Android, `/dev/urandom` on Linux, `arc4random_buf` on Apple.
 *
 * A stateless-reset token is a credential: whoever can produce it can end the connection (RFC 9000 §10.3), and
 * connection ids must not let one connection be linked to another (§5.1). So the class is final, its constructor is
 * private and takes nothing, and no function that draws takes a source: there is no seed, and no other generator,
 * for a caller to pass.
 *
 * Any thread may draw, with no lock of ours: `SecureRandom` synchronises itself, and every native draw is its own
 * system call. A source that cannot produce bytes throws [EntropyUnavailableException]; nothing falls back to a
 * weaker one.
 */
internal expect class SystemEntropy private constructor() {
    /** 64 fresh random bits. */
    fun nextLong(): Long

    companion object {
        /** The source the client connections of the process share. */
        val shared: SystemEntropy

        /**
         * A source no other owner draws from, where the platform's source takes a lock: a server's loop draws every
         * id it issues from one of these, so its receive phase never waits for a client thread inside [shared].
         */
        fun unshared(): SystemEntropy
    }
}

/**
 * A connection id for this endpoint to issue: [QUIC_ISSUED_CONN_ID_LEN] random bytes from [factory], ready to read.
 * The caller frees it.
 */
internal fun SystemEntropy.connectionId(factory: BufferFactory): PlatformBuffer {
    val id = factory.allocate(QUIC_ISSUED_CONN_ID_LEN.bytes)
    id.writeLong(nextLong())
    id.writeLong(nextLong())
    id.resetForRead()
    return id
}

/** Why the operating system's random source could not be read. */
internal enum class EntropyFailure {
    /** The source could not be opened. */
    Unopenable,

    /** A read failed. */
    ReadFailed,

    /** A read returned end of file or fewer bytes than asked for with no error. */
    ReadTruncated,
}

/** The operating system's random source failed with [failure], reporting [errno] (0 when none was set). */
internal class EntropyUnavailableException(
    val failure: EntropyFailure,
    val errno: Int,
) : IllegalStateException("operating system entropy unavailable: $failure (errno $errno)")
