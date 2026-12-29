@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.TransferTotal

/**
 * The content of a request: its body. (RFC 9110 says content for what a message carries, and field for what most libraries call a header.)
 * Its type says whether it can be sent again: a redirect that keeps the method (307, 308) and a move to another
 * connection need that. [Whole] can, from its first byte; [Streamed] is written once.
 */
@ExperimentalHttpApi
public sealed interface HttpContent {
    /** None. */
    public object None : HttpContent {
        override fun toString(): String = "HttpContent.None"
    }

    /** A value and how it is written: encoded when the call is made, off a main thread, in the client's memory. Made with [of]. */
    public class Whole internal constructor(
        private val contentType: String,
        /** Gives an exchange the value, encoded. */
        internal val fill: suspend (Exchange) -> Unit,
    ) : HttpContent {
        override fun toString(): String = "HttpContent.Whole($contentType)"
    }

    /** Content written while the call runs, once. Made with [streamed]. */
    public class Streamed internal constructor(
        internal val contentType: String,
        internal val total: TransferTotal,
        internal val write: suspend RequestBody.() -> Unit,
    ) : HttpContent {
        override fun toString(): String = "HttpContent.Streamed($contentType, $total)"
    }

    public companion object {
        /** [value] as [encoder] writes it. */
        public fun <B> of(
            encoder: BodyEncoder<B>,
            value: B,
        ): Whole = Whole(encoder.contentType) { it.body(encoder, value) }

        /**
         * What [write] writes, typed [contentType], of the size [total]. [write] runs in the caller's context beside the call, once a
         * connection asks for the content, and is cancelled when the call is over; its return ends the content. What it throws ends the
         * call and is thrown to the call's caller. With a known [total], exactly that many bytes must be written.
         */
        @OptIn(ExperimentalIoApi::class)
        public fun streamed(
            contentType: String,
            total: TransferTotal,
            write: suspend RequestBody.() -> Unit,
        ): Streamed = Streamed(contentType, total, write)
    }
}
