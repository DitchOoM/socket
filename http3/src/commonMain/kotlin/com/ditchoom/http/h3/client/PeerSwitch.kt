package com.ditchoom.http.h3.client

import com.ditchoom.buffer.ByteCount
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.outcome.Value

/** What the peer's SETTINGS say of something that is off unless they turn it on. */
@ExperimentalHttpApi
public enum class PeerSwitch {
    /** They do not name it: it is off, and the peer may not know it at all. */
    NotSent,

    /** They name it, with another value than 1. */
    Off,

    /** They name it with 1. */
    On,
}

/** How large a field section the peer takes (`SETTINGS_MAX_FIELD_SECTION_SIZE`, RFC 9114 section 4.2.2). */
@ExperimentalHttpApi
public sealed interface FieldSectionLimit {
    /** The peer named no limit. */
    public data object Unlimited : FieldSectionLimit

    /** No more than [size]: names, values and 32 bytes for each field. */
    @Value
    public class AtMost(
        public val size: ByteCount,
    ) : FieldSectionLimit
}

/** The limit as a number of bytes, [Long.MAX_VALUE] with none. */
internal val FieldSectionLimit.sizeOrMax: Long
    get() =
        when (this) {
            is FieldSectionLimit.AtMost -> size.inWholeBytes
            FieldSectionLimit.Unlimited -> Long.MAX_VALUE
        }
