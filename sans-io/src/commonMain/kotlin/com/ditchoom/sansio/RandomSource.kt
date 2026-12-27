package com.ditchoom.sansio

import com.ditchoom.buffer.WriteBuffer

/**
 * Where a machine gets the random values its protocol needs (a WebSocket's masking keys and handshake key, a nonce): the
 * session's [Session.random]. A machine takes no other source. Live it is the platform's secure source; a session that records
 * keeps each value drawn ([RandomUsed]) so a replay draws the same ones.
 */
@ExperimentalSansIoApi
@SubclassOptInRequired(InternalSansIoApi::class)
public interface RandomSource {
    /** 32 random bits. */
    public fun nextInt(): Int

    /** Fills what remains of [buffer]'s room, from its position, with random bytes. */
    public fun fill(buffer: WriteBuffer)

    public companion object {
        /**
         * The platform's secure source itself, for a core that lives outside the library and takes a [RandomSource] (a protocol machine
         * in another repository): the same draws the transports use, with no seed to give and nothing to replace it. A test that needs
         * fixed values passes its own [RandomSource] to the core; production code never can.
         */
        public val System: RandomSource get() = SystemRandomSource
    }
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
