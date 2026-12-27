@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RedirectChain
import com.ditchoom.http.Trailers
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.ReceiveStream
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.TransferProgress

/**
 * A 2xx response as the block of a call reads it: lent, valid until the block returns. What the block returns is the call's value and all
 * that leaves it; to keep a head use `head.toHead(BufferFactory.managed())`, to keep bytes `retain()` or `copy()` them.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
@SubclassOptInRequired(InternalHttpApi::class)
public interface HttpResponse {
    /** The final head. When the client added `Accept-Encoding` and the content came compressed, it has no `Content-Encoding` and no `Content-Length`. */
    public val head: ReceivedHead

    /**
     * The content, as it arrives: every [ReceiveStream] verb, read in the connection's own memory with no copy. A slow reader slows the
     * server, not the memory. What the block leaves unread is never waited for: HTTP/2 and HTTP/3 reset the one stream; HTTP/1.1
     * closes its connection, unless at most 16 KiB of a declared length are still to come: those are dropped as they arrive.
     */
    public val body: ReceiveStream

    /** The trailing field section: [Trailers.NotReached] until a read of [body] returned its end. */
    public fun trailers(): Trailers

    /** The redirects that led here. */
    public val chain: RedirectChain

    /** How far the content has come, in bytes of the network: packed ones when it came compressed. */
    public val download: TransferProgress
}
