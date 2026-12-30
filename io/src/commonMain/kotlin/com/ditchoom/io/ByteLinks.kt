@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.codec.DEFAULT_MAX_FRAME_BYTES
import com.ditchoom.sansio.LinkMemory

/**
 * The receiving half of a link of ordered bytes. Read it with [read] and [readEach]: as bytes, or with a decoder message by message.
 * Bytes a read leaves are the next one's, whichever of these it is. A link has one reader at a time: a read started while another runs, its block included, throws
 * [ReadInProgress].
 */
@OptIn(InternalIoApi::class)
@SubclassOptInRequired(InternalIoApi::class)
interface ByteIn {
    /** How long a read waits for bytes when the call names no other policy. */
    val readPolicy: Deadline

    /** The largest message a [read] with a decoder takes when the call names no other bound; 4 MiB unless the link was configured otherwise. */
    val maxFrameBytes: ByteCount get() = DEFAULT_MAX_FRAME_BYTES

    /** What the read verbs are inlined over. */
    @InternalIoApi
    val scopedReads: ScopedReads
}

/**
 * The sending half of a link of ordered bytes. [write], [queue] and [flush] from any number of coroutines: each call's bytes go out whole, and
 * one caller's calls in the order it made them, whichever of the three they are. Between two callers the order is that of their calls when one
 * returned before the other was made, and open when they ran at the same time.
 *
 * **What an answer says.** [queue]: the message is in our memory. [write], in every form: the link took it, and all that was queued before it.
 * [flush]: the link took what was queued. The link taking a message is, by what is under it:
 *
 * - TCP, with TLS too: the operating system has the bytes (they are in its send buffer). On Apple that is Network.framework, which copied them
 *   and may still send them later; a failure it meets then is answered by the next call.
 * - a tunnel, and a stream of HTTP/2: the peer's windows let the bytes go, and the connection under it wrote them as above.
 * - a stream over QUIC (WebTransport and HTTP/3 content over it too): the QUIC connection has them, in its send queue in this process. It sends
 *   and repeats them with no further call; they reach the operating system as the peer's windows and the congestion control allow.
 * - a stream of the browser: the browser has them. A file: the system has them, not the disk ([flush]).
 *
 * On none of them does it say that the peer has read the bytes, or has got them: only an answer of the peer says that.
 *
 * **What becomes of a queued message.** It leaves by itself, soon ([queue]). [SendStream.closeWrite] and a graceful close send it before our end. An immediate end (`abort`, a
 * reset) drops it. When the connection dies it is dropped, and the next [queue], [write] or [flush] answers why. A cancelled caller changes nothing for it.
 *
 * One call is one message, however many buffers or pieces it was given. A write whose caller leaves, or whose deadline passes, before
 * any of it went sends nothing, and the link goes on. With a part of it gone, either the rest still goes or the direction is cut: the
 * peer reads a reset or the connection's end, never the next message and never a clean end, and later writes fail with that end.
 */
@OptIn(InternalIoApi::class)
@SubclassOptInRequired(InternalIoApi::class)
interface ByteOut : LinkMemory {
    /** How long a send waits for the peer to take bytes when the call names no other policy. */
    val writePolicy: Deadline

    /** What the send verbs are inlined over. */
    @InternalIoApi
    val scopedSends: ScopedSends

    /** Where this link's writes are built: the memory it hands to the operating system ([ScopedSends.memory]). */
    override val memory: BufferFactory get() = scopedSends.memory
}
