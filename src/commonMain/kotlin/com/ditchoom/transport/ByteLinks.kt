package com.ditchoom.transport

import com.ditchoom.buffer.codec.DEFAULT_MAX_FRAME_BYTES
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.WritePolicy

/**
 * The receiving half of a link of ordered bytes. Read it with [read], [readEach], [receive] and [receiveEach].
 * Bytes a read leaves are the next one's, whichever of these it is. A link has one reader at a time: a read started while another runs, its block included, throws
 * [ReadInProgress].
 */
@OptIn(InternalSocketApi::class)
@SubclassOptInRequired(InternalSocketApi::class)
interface ByteIn {
    /** How long a read waits for bytes when the call names no other policy. */
    val readPolicy: ReadPolicy

    /** The largest message [receive] takes when the call names no other bound; 4 MiB unless the link was configured otherwise. */
    val maxFrameBytes: Int get() = DEFAULT_MAX_FRAME_BYTES

    /** What the read verbs are inlined over. */
    @InternalSocketApi
    val scopedReads: ScopedReads
}

/**
 * The sending half of a link of ordered bytes. [send] from any number of coroutines: each call's bytes go out whole, and
 * one caller's calls in the order it made them.
 */
@OptIn(InternalSocketApi::class)
@SubclassOptInRequired(InternalSocketApi::class)
interface ByteOut {
    /** How long a send waits for the peer to take bytes when the call names no other policy. */
    val writePolicy: WritePolicy

    /** What the send verbs are inlined over. */
    @InternalSocketApi
    val scopedSends: ScopedSends
}
