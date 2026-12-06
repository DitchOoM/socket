package com.ditchoom.sansio.call

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlin.time.Duration

/**
 * Where a call picks up after a reconnect. Closed by construction: there is a token, or there is not. First user: SSE
 * (`Last-Event-ID` and the server's `retry:`); reusable for gRPC and HTTP range resumes.
 */
@ExperimentalSansIoApi
public sealed interface Resume {
    /** From the start: no token. */
    public object FromStart : Resume {
        override fun toString(): String = "Resume.FromStart"
    }

    /** From [token], not before [notBefore] has passed (a server's retry delay). */
    public class From(
        public val token: ResumeToken,
        public val notBefore: Duration,
    ) : Resume {
        override fun toString(): String = "Resume.From($token, notBefore=$notBefore)"
    }
}

/** An opaque resume token: the bytes the peer gave, owned by the token (a producer hands over bytes it will not reuse). */
@ExperimentalSansIoApi
public class ResumeToken(
    public val bytes: ReadBuffer,
) {
    override fun toString(): String = "ResumeToken(${bytes.remaining()} bytes)"
}
