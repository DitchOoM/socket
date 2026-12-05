package com.ditchoom.socket.quic.core.demux

import com.ditchoom.socket.quic.SystemEntropy
import com.ditchoom.socket.quic.core.life.SpareId
import com.ditchoom.socket.quic.core.observe.LoopOnly
import com.ditchoom.socket.quic.core.udp.NativeBytes

/**
 * The secret a server derives its stateless reset tokens from (RFC 9000 §10.3.2). It is drawn from [SystemEntropy] and
 * nothing reads it back: it never leaves the servers that hold it, and no log, trace or flight recording names it.
 */
internal sealed interface ResetKey {
    /** A key the server draws when it is built: it resets the clients of its own connections only, and only until it closes. */
    data object PerServer : ResetKey

    /**
     * One key every server built with it holds, so a server that takes over an address from another resets the clients
     * of the connections the other one held.
     */
    class Shared private constructor(
        internal val words: LongArray,
    ) : ResetKey {
        override fun toString(): String = "ResetKey.Shared"

        companion object {
            fun drawn(random: SystemEntropy = SystemEntropy.shared): Shared = Shared(LongArray(KEY_WORDS) { random.nextLong() })
        }
    }

    companion object {
        /** A key is 256 bits. */
        const val KEY_WORDS = 4
    }
}

/**
 * Each connection id's stateless reset token, derived from the id and the server's [ResetKey] and kept nowhere (RFC 9000
 * §10.3.2): the first 16 bytes of HMAC-SHA256 under the key of a domain word and the id. A server that lost a
 * connection derives the token the connection advertised for its id, so its reset is one the peer accepts; one that
 * does not hold the key cannot. The peer compares the token in constant time (quiche's `verify_slices_are_equal`); the
 * server never compares one.
 *
 * The loop derives one for every id it issues, so a derivation allocates nothing and touches no buffer: the key's two
 * padded blocks are compressed once, here, and each token costs two compressions in word arrays. Loop thread only: the
 * scratch is shared across calls, and wiped after each.
 */
@LoopOnly
internal class ResetTokens(
    key: ResetKey,
    random: SystemEntropy,
) {
    private val sha = Sha256Words()
    private val block = IntArray(Sha256Words.BLOCK_WORDS)
    private val state = IntArray(Sha256Words.STATE_WORDS)

    /** SHA-256's state after the key's inner and outer padded blocks: the key itself is not kept. */
    private val inner = IntArray(Sha256Words.STATE_WORDS)
    private val outer = IntArray(Sha256Words.STATE_WORDS)

    init {
        val words =
            when (key) {
                is ResetKey.PerServer -> LongArray(ResetKey.KEY_WORDS) { random.nextLong() }
                is ResetKey.Shared -> key.words.copyOf()
            }
        padded(words, IPAD, inner)
        padded(words, OPAD, outer)
        words.fill(0L)
    }

    /** A spare id whose halves are [c0] and [c1], carrying its token. */
    fun spare(
        c0: Long,
        c1: Long,
    ): SpareId {
        derive(c0, c1)
        val spare = SpareId(c0, c1, wordPair(0), wordPair(2))
        wipe()
        return spare
    }

    /** Writes the token of the id whose halves are [c0] and [c1] into [into] at [offset], as it goes on the wire. */
    fun write(
        c0: Long,
        c1: Long,
        into: NativeBytes,
        offset: Int,
    ) {
        derive(c0, c1)
        for (i in 0 until TOKEN_BYTES) into.putByte(offset + i, (state[i / WORD_BYTES] ushr (24 - 8 * (i % WORD_BYTES))).toByte())
        wipe()
    }

    fun free() {
        inner.fill(0)
        outer.fill(0)
        wipe()
    }

    /** Compresses the key's block, each word xored with [pad], from SHA-256's initial value into [into]. */
    private fun padded(
        key: LongArray,
        pad: Int,
        into: IntArray,
    ) {
        for (i in 0 until Sha256Words.BLOCK_WORDS) {
            val word = if (i / 2 < ResetKey.KEY_WORDS) key[i / 2] else 0L
            block[i] = (if (i % 2 == 0) (word ushr 32).toInt() else word.toInt()) xor pad
        }
        Sha256Words.IV.copyInto(into)
        sha.compress(into, block)
        block.fill(0)
    }

    /** Leaves HMAC-SHA256 of [DOMAIN], [c0] and [c1] under the key in [state]. */
    private fun derive(
        c0: Long,
        c1: Long,
    ) {
        block.fill(0)
        putLong(0, DOMAIN)
        putLong(2, c0)
        putLong(4, c1)
        block[6] = FINAL_BIT
        block[15] = (Sha256Words.BLOCK_WORDS * WORD_BYTES + MESSAGE_BYTES) * 8
        inner.copyInto(state)
        sha.compress(state, block)
        block.fill(0)
        state.copyInto(block)
        block[Sha256Words.STATE_WORDS] = FINAL_BIT
        block[15] = (Sha256Words.BLOCK_WORDS * WORD_BYTES + DIGEST_BYTES) * 8
        outer.copyInto(state)
        sha.compress(state, block)
        block.fill(0)
    }

    private fun putLong(
        at: Int,
        value: Long,
    ) {
        block[at] = (value ushr 32).toInt()
        block[at + 1] = value.toInt()
    }

    /** The digest's words [at] and the one after, as the eight bytes they are on the wire read big-endian. */
    private fun wordPair(at: Int): Long = (state[at].toLong() shl 32) or (state[at + 1].toLong() and 0xFFFFFFFFL)

    private fun wipe() = state.fill(0)

    companion object {
        /** RFC 9000 §10.3: a token is the last 16 bytes of a reset. */
        const val TOKEN_BYTES = 16
        private const val WORD_BYTES = 4
        private const val DIGEST_BYTES = 32

        /** The inner message: the domain word and the id's two halves. */
        private const val MESSAGE_BYTES = 24
        private const val IPAD = 0x36363636
        private const val OPAD = 0x5C5C5C5C
        private const val FINAL_BIT = 0x80000000.toInt() // SHA-256 padding: the 0x80 byte after the message, as a big-endian word

        /** "SRST_TOK": keeps these digests apart from every other digest under any key. */
        private const val DOMAIN = 0x535253545F544F4BL
    }
}
