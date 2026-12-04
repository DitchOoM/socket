package com.ditchoom.socket.quic.core.demux

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.socket.quic.SystemEntropy
import com.ditchoom.socket.quic.core.life.SpareId
import com.ditchoom.socket.quic.core.observe.LoopOnly
import com.ditchoom.socket.quic.core.udp.NativeBytes
import com.ditchoom.socket.quic.sha256Into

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
 * server never compares one. Loop thread only: the scratch is shared across calls, and wiped after each.
 */
@LoopOnly
internal class ResetTokens(
    factory: BufferFactory,
    key: ResetKey,
    random: SystemEntropy,
) {
    private val key =
        when (key) {
            is ResetKey.PerServer -> LongArray(ResetKey.KEY_WORDS) { random.nextLong() }
            is ResetKey.Shared -> key.words.copyOf()
        }
    private val work = factory.allocate(WORK_BYTES)
    private val inner = factory.allocate(DIGEST_BYTES)
    private val digest = factory.allocate(DIGEST_BYTES)

    /** A spare id whose halves are [c0] and [c1], carrying its token. */
    fun spare(
        c0: Long,
        c1: Long,
    ): SpareId {
        derive(c0, c1)
        val spare = SpareId(c0, c1, digest.getLong(0), digest.getLong(WORD))
        wipe(digest)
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
        for (i in 0 until TOKEN_BYTES) into.putByte(offset + i, digest[i])
        wipe(digest)
    }

    fun free() {
        key.fill(0L)
        work.freeNativeMemory()
        inner.freeNativeMemory()
        digest.freeNativeMemory()
    }

    /** Leaves HMAC-SHA256 of [DOMAIN], [c0] and [c1] under the key in [digest]; nothing the key touched stays in [work] or [inner]. */
    private fun derive(
        c0: Long,
        c1: Long,
    ) {
        work.resetForWrite()
        for (i in 0 until BLOCK_WORDS) work.writeLong(keyWord(i) xor IPAD)
        work.writeLong(DOMAIN)
        work.writeLong(c0)
        work.writeLong(c1)
        work.resetForRead()
        inner.resetForWrite()
        sha256Into(work, inner)
        work.resetForWrite()
        for (i in 0 until BLOCK_WORDS) work.writeLong(keyWord(i) xor OPAD)
        for (i in 0 until DIGEST_BYTES step WORD) work.writeLong(inner.getLong(i))
        work.resetForRead()
        digest.resetForWrite()
        sha256Into(work, digest)
        wipe(work)
        wipe(inner)
    }

    private fun keyWord(index: Int): Long = if (index < ResetKey.KEY_WORDS) key[index] else 0L

    private fun wipe(buffer: PlatformBuffer) {
        buffer.resetForWrite()
        while (buffer.remaining() >= WORD) buffer.writeLong(0L)
    }

    companion object {
        /** RFC 9000 §10.3: a token is the last 16 bytes of a reset. */
        const val TOKEN_BYTES = 16
        private const val WORD = 8
        private const val BLOCK_WORDS = 8
        private const val DIGEST_BYTES = 32
        private const val WORK_BYTES = (BLOCK_WORDS + 4) * WORD
        private const val IPAD = 0x3636363636363636L
        private const val OPAD = 0x5C5C5C5C5C5C5C5CL

        /** "SRST_TOK": keeps these digests apart from every other digest under any key. */
        private const val DOMAIN = 0x535253545F544F4BL
    }
}
