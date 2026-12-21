package com.ditchoom.http

import com.ditchoom.buffer.ByteCount
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure

/**
 * What became of the answer to one request, the same for every HTTP version: the value a server handler returns, and the only way
 * to get one is to answer (a handler that answers nothing does not compile, and nothing answers for it). The constructors are for
 * the HTTP family's own modules ([InternalHttpApi]); a handler cannot forge one. Sealed: a `when` needs no `else`.
 */
@ExperimentalHttpApi
public sealed interface Responded {
    /** The whole response was written, its end included. [bytes] is the content's length. (An acknowledgement is not knowable on every version.) */
    public class Sent
        @InternalHttpApi
        constructor(
            public val bytes: ByteCount,
        ) : Responded {
            override fun equals(other: Any?): Boolean = other is Sent && other.bytes == bytes

            override fun hashCode(): Int = bytes.hashCode()

            override fun toString(): String = "Responded.Sent($bytes)"
        }

    /** The stream ended with a reset instead of an answer, or the peer reset it: [code] is the protocol's own, as an [EndCode]. */
    public class Reset
        @InternalHttpApi
        constructor(
            public val code: EndCode,
        ) : Responded {
            override fun equals(other: Any?): Boolean = other is Reset && other.code == code

            override fun hashCode(): Int = code.hashCode()

            override fun toString(): String = "Responded.Reset($code)"
        }

    /** Nothing of the response left before the connection ended, or the answer was refused (a bad head): [why] says. Safe to say the client saw no answer. */
    public class NotSent
        @InternalHttpApi
        constructor(
            public val why: Failure,
        ) : Responded {
            override fun equals(other: Any?): Boolean = other is NotSent && other.why == why

            override fun hashCode(): Int = why.hashCode()

            override fun toString(): String = "Responded.NotSent($why)"
        }

    /** The head, and maybe [bytes] of the content, was handed to the connection and the connection ended before the end of the response: the client may have seen some of it. */
    public class SentNoAck
        @InternalHttpApi
        constructor(
            public val why: Failure,
            public val bytes: ByteCount,
        ) : Responded {
            override fun equals(other: Any?): Boolean = other is SentNoAck && other.why == why && other.bytes == bytes

            override fun hashCode(): Int = 31 * why.hashCode() + bytes.hashCode()

            override fun toString(): String = "Responded.SentNoAck($why, $bytes)"
        }

    /** A second answer to the same request: nothing was written, [first] is how the first one ended. */
    public class AlreadyAnswered
        @InternalHttpApi
        constructor(
            public val first: Responded,
        ) : Responded {
            override fun equals(other: Any?): Boolean = other is AlreadyAnswered && other.first == first

            override fun hashCode(): Int = first.hashCode()

            override fun toString(): String = "Responded.AlreadyAnswered($first)"
        }
}
