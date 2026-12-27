package com.ditchoom.sansio

import com.ditchoom.buffer.ByteCount

/**
 * What a flow-controlled session's peer may have sent at once that nobody has read: what its transport must be able to hold so that a flow
 * nobody reads never stops the others.
 */
@InternalSansIoApi
public sealed interface Unread {
    /** The session has no windows, or does not say: the transport holds what its owner allows. */
    public object Unsaid : Unread {
        override fun toString(): String = "Unread.Unsaid"
    }

    /** At most [octets] in all, of at most [flows] flows. */
    public class AtMost(
        public val octets: ByteCount,
        public val flows: Int,
    ) : Unread {
        override fun toString(): String = "Unread.AtMost($octets of $flows flows)"
    }
}
