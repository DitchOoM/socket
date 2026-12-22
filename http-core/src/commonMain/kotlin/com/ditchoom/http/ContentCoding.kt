package com.ditchoom.http

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.sansio.Mark
import kotlin.jvm.JvmInline

/**
 * A content coding (RFC 9110 §8.4.1), compared without case and kept in lower case. An open set: the IANA registry
 * grows, so any token is a coding and the registered ones are constants.
 *
 * @throws InvalidSyntax when [token] is not a token.
 */
@InternalHttpApi
@ExperimentalHttpApi
@JvmInline
public value class ContentCoding private constructor(
    public val token: String,
) {
    override fun toString(): String = token

    public companion object {
        public val Identity: ContentCoding = ContentCoding("identity")
        public val Gzip: ContentCoding = ContentCoding("gzip")
        public val Deflate: ContentCoding = ContentCoding("deflate")
        public val Compress: ContentCoding = ContentCoding("compress")

        /** RFC 7932. */
        public val Br: ContentCoding = ContentCoding("br")

        /** RFC 8878. */
        public val Zstd: ContentCoding = ContentCoding("zstd")

        private val registered = arrayOf(Identity, Gzip, Deflate, Compress, Br, Zstd)

        /** The coding named [token], the constant when it is registered. */
        public fun of(token: String): ContentCoding {
            if (!Syntax.isToken(token)) throw InvalidSyntax(SyntaxKind.ContentCoding, firstNonToken(token))
            for (known in registered) if (known.token.equals(token, ignoreCase = true)) return known
            return ContentCoding(token.lowercase())
        }

        /** The coding named by the octets of [buffer] at `[from, to)`, already known to be a token. */
        @InternalHttpApi
        public fun of(
            buffer: ReadBuffer,
            from: Int,
            to: Int,
        ): ContentCoding {
            for (known in registered) if (sameToken(known.token, buffer, from, to)) return known
            return ContentCoding(latin1Of(buffer, from, to).lowercase())
        }

        private fun sameToken(
            token: String,
            buffer: ReadBuffer,
            from: Int,
            to: Int,
        ): Boolean {
            if (token.length != to - from) return false
            for (i in token.indices) if (Syntax.lower(buffer[from + i].toInt() and 0xFF) != token[i].code) return false
            return true
        }
    }
}

/**
 * A content coding the HTTP client and server apply to bodies (gzip, br, zstd), supplied by the application or a
 * codec module, so `http-core` carries no compression library. One user-implemented type (stability rule R1).
 */
@InternalHttpApi
@ExperimentalHttpApi
public interface ContentCodec {
    /** The coding this codec reads and writes. */
    public val coding: ContentCoding

    /** A new decoder for one body. */
    public fun decoder(): CodingStep

    /** A new encoder for one body. */
    public fun encoder(): CodingStep
}

/**
 * One direction of a coding over one body, fed in pieces. Confined, like a machine: no I/O, no blocking, no user code.
 */
@InternalHttpApi
@ExperimentalHttpApi
public interface CodingStep {
    /**
     * Reads what it can of [input] and writes what it can into [output]; positions on return say how much. [mark] is
     * [Mark.Finished] with the body's last piece, so the step writes its trailer once [input] is drained. Answers
     * whether more output is owed for what it was given so far (call again with more room).
     */
    public fun step(
        input: ReadBuffer,
        output: WriteBuffer,
        mark: Mark,
    ): Owed
}

/** Whether a [CodingStep] still owes output for the input it took. */
@InternalHttpApi
@ExperimentalHttpApi
@JvmInline
public value class Owed private constructor(
    private val raw: Int,
) {
    override fun toString(): String = if (raw == 0) "Owed.Nothing" else "Owed.More"

    public companion object {
        /** Everything it was given is out. */
        public val Nothing: Owed = Owed(0)

        /** It has more to write: call again with room. */
        public val More: Owed = Owed(1)
    }
}
