package com.ditchoom.websocket

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.Utf8Checked
import com.ditchoom.buffer.Utf8Checker

/**
 * Resumable UTF-8 validation (RFC 3629; RFC 6455 §8.1 requires it of every text message, §5.6 names the type): bytes are
 * checked in place as each piece arrives, across frames and inflate chunks, so invalid text fails at the piece that holds the
 * first bad byte (Autobahn 6.4 fail-fast) and nothing is decoded. Rejects overlongs, surrogates and code points past U+10FFFF.
 * It is the buffer library's [Utf8Checker]: a code point split across pieces is carried in its state, and at the end of the message
 * it hands out the library's [Utf8Checked] proof, so the one check is the only one. No allocation.
 */
internal class PieceChecker {
    private val checker = Utf8Checker()

    /** Whether no sequence is open: a message may end here. */
    val atBoundary: Boolean get() = checker.atBoundary

    /** The proof for everything checked since [reset]; [Utf8Checked.Empty] while a character is open (a message does not end there). */
    val proof: Utf8Checked get() = checker.prove(onValid = { it }, onIncomplete = { Utf8Checked.Empty })

    fun reset() = checker.reset()

    /** Checks `[from, to)` of [bytes] (absolute indices; position and limit untouched). False at the piece with the first bad byte. */
    fun check(
        bytes: ReadBuffer,
        from: Int,
        to: Int,
    ): Boolean = checker.check(bytes, from, to - from)
}
