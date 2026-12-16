package com.ditchoom.sansio

import com.ditchoom.buffer.WriteBuffer

/**
 * Where a machine gets the random values its protocol needs (a WebSocket's masking keys and handshake key, a nonce): the
 * session's [Session.random]. A machine takes no other source. Live it is the platform's secure source; a session that records
 * keeps each value drawn ([RandomUsed]) so a replay draws the same ones.
 */
@ExperimentalSansIoApi
public interface RandomSource {
    /** 32 random bits. */
    public fun nextInt(): Int

    /** Fills what remains of [buffer]'s room, from its position, with random bytes. */
    public fun fill(buffer: WriteBuffer)
}

/**
 * Marks what puts values of a replay in place of the machine's randomness: a session whose [RandomSource] is not the platform's.
 * Only a replay needs it; the compiler asks for the opt-in so it shows in review.
 */
@RequiresOptIn(level = RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
@kotlin.annotation.Target(AnnotationTarget.FUNCTION, AnnotationTarget.CONSTRUCTOR, AnnotationTarget.CLASS)
public annotation class ReplaysRandomness

/** The platform's secure source, as a [RandomSource]. */
internal object SystemRandomSource : RandomSource {
    override fun nextInt(): Int = SystemEntropy.shared.nextInt()

    override fun fill(buffer: WriteBuffer) {
        var left = buffer.remaining()
        while (left >= Int.SIZE_BYTES) {
            buffer.writeInt(SystemEntropy.shared.nextInt())
            left -= Int.SIZE_BYTES
        }
        if (left > 0) {
            var word = SystemEntropy.shared.nextInt()
            while (left-- > 0) {
                buffer.writeByte(word.toByte())
                word = word ushr Byte.SIZE_BITS
            }
        }
    }
}

/**
 * The platform's cryptographically secure random source, and the only one the library's machines draw from: `SecureRandom` on
 * the JVM and Android, `arc4random_buf` on Apple, `/dev/urandom` on Linux, `crypto.getRandomValues` on JS and Wasm. The class is
 * final and its constructor private and takes nothing: there is no seed, and no other generator, for a caller to pass. A source
 * that cannot produce bytes throws; nothing falls back to a weaker one.
 */
internal expect class SystemEntropy private constructor() {
    /** 32 fresh random bits. */
    fun nextInt(): Int

    companion object {
        val shared: SystemEntropy
    }
}

/** The operating system's random source could not be read. */
internal class EntropyUnavailable : IllegalStateException()
