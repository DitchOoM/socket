@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.codec.DEFAULT_MAX_FRAME_BYTES
import com.ditchoom.sansio.LinkMemory

/**
 * The receiving half of a link of ordered bytes. Read it with [read], [readEach], [receive] and [receiveEach].
 * Bytes a read leaves are the next one's, whichever of these it is. A link has one reader at a time: a read started while another runs, its block included, throws
 * [ReadInProgress].
 */
@OptIn(InternalIoApi::class)
@SubclassOptInRequired(InternalIoApi::class)
interface ByteIn {
    /** How long a read waits for bytes when the call names no other policy. */
    val readPolicy: Deadline

    /** The largest message [receive] takes when the call names no other bound; 4 MiB unless the link was configured otherwise. */
    val maxFrameBytes: ByteCount get() = DEFAULT_MAX_FRAME_BYTES

    /** What the read verbs are inlined over. */
    @InternalIoApi
    val scopedReads: ScopedReads
}

/**
 * The sending half of a link of ordered bytes. [send] from any number of coroutines: each call's bytes go out whole, and
 * one caller's calls in the order it made them.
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
