package com.ditchoom.io.datagram

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.io.InternalIoApi

/**
 * One datagram socket as a loop passes over it: the datagram counterpart of [com.ditchoom.io.ByteLink]. A `ByteLink` is
 * suspending and a driver calls it one call at a time; a `DatagramLink` never suspends and never blocks, and the loop
 * thread calls it once per wake: [send] what is ready, [receive] what waits, then sleep until [waits] says to wake.
 *
 * One thread uses a link at a time (the loop's, or the caller that holds its lane). A link's [capability] only steps
 * down: a kernel that refuses a batched call is answered by the next simpler one, and never the other way.
 */
@InternalIoApi
interface DatagramLink {
    /** What one call of this link carries. Read each pass; it can only step down. */
    val capability: LinkCapability

    /** What the loop waits on to learn this link has something to do. */
    val waits: LinkWaits

    /** Sends the datagrams of [records] in order, as many as the network takes this pass. Never blocks. */
    fun send(records: SendRecords): SendResult

    /** Receives what waits into [into]. Never blocks. */
    fun receive(into: ReceiveRecords): ReceiveResult

    /** Nothing more will be sent to or expected from [peer]: a link that keeps state per peer drops it; others do nothing. */
    fun forget(peer: PeerKey)

    /** Closes the link: every socket it holds. */
    fun close(): LinkClosed
}

/** How many datagrams one call of a link carries, in each direction. */
@InternalIoApi
class LinkCapability(
    val send: SendBatching,
    val receive: ReceiveBatching,
)

/** How a link sends. */
@InternalIoApi
sealed interface SendBatching {
    /** One datagram per call. */
    data object OneByOne : SendBatching

    /** Several datagrams per call (`sendmmsg`, `sendmsg_x`), at most [maxDatagrams]. */
    class Multi(
        val maxDatagrams: Int,
    ) : SendBatching

    /** As [Multi], and one record may be several datagrams of one size cut by the kernel (`UDP_SEGMENT`), at most [maxSegments]. */
    class Segmented(
        val maxDatagrams: Int,
        val maxSegments: Int,
    ) : SendBatching
}

/** How a link receives. */
@InternalIoApi
sealed interface ReceiveBatching {
    /** One datagram per call. */
    data object OneByOne : ReceiveBatching

    /** Several datagrams per call (`recvmmsg`, `recvmsg_x`), at most [max]. */
    class Multi(
        val max: Int,
    ) : ReceiveBatching

    /** As [Multi], and the kernel joins datagrams of one size into one record (`UDP_GRO`). */
    class Coalesced(
        val max: Int,
    ) : ReceiveBatching
}

/** What wakes the loop for a link. */
@InternalIoApi
sealed interface LinkWaits {
    /** The loop waits on the link's descriptor [fd] becoming ready. */
    class Readiness(
        val fd: Int,
    ) : LinkWaits

    /** The link's completion ring wakes the loop. */
    data object Completions : LinkWaits

    /** The platform calls back, and the link wakes the loop itself. */
    data object Callbacks : LinkWaits
}

/** The explicit congestion notification bits of a datagram. */
@InternalIoApi
enum class EcnMark { NotEct, Ect1, Ect0, CongestionExperienced }

/**
 * The datagrams a pass has to send, in order, in one block of [memory]: record `i` is [length] bytes at [offset].
 * Records the network did not take stay for the next pass.
 */
@InternalIoApi
interface SendRecords {
    /** How many records are pending. */
    val count: Int

    val memory: PlatformBuffer

    fun offset(index: Int): Int

    fun length(index: Int): Int

    /** The size of each datagram of record [index] when the kernel cuts it, or its [length] when it is one datagram. */
    fun segmentSize(index: Int): Int

    /** Where record [index] goes, or [PeerKey.Unknown] on a connected link. */
    fun target(index: Int): PeerKey

    /** The local end record [index] leaves from, or [PeerKey.Unknown] where the kernel chooses. */
    fun source(index: Int): PeerKey

    fun mark(index: Int): EcnMark
}

/** The slots a pass receives into: the link fills them in order and says how many. */
@InternalIoApi
interface ReceiveRecords {
    /** How many records the slots take. */
    val capacity: Int

    val memory: PlatformBuffer

    /** Slot [index] holds [length] bytes at [offset], from [peer], that arrived on [arrivedOn] ([PeerKey.Unknown] where the link does not tell). */
    fun fill(
        index: Int,
        offset: Int,
        length: Int,
        peer: PeerKey,
        arrivedOn: PeerKey,
        mark: EcnMark,
    )
}

/** What a [DatagramLink.send] did. */
@InternalIoApi
sealed interface SendResult {
    /** The network took the first [count] records. */
    class Took(
        val count: Int,
    ) : SendResult

    /** Nothing was taken: [refusal] says why. */
    class Refused(
        val refusal: DatagramRefusal,
    ) : SendResult
}

/** What a [DatagramLink.receive] did. */
@InternalIoApi
sealed interface ReceiveResult {
    /** [count] slots are filled. */
    class Got(
        val count: Int,
    ) : ReceiveResult

    /** Nothing waited. */
    data object Empty : ReceiveResult

    /** [count] slots are filled and more waits: call again without sleeping. */
    class Backlog(
        val count: Int,
    ) : ReceiveResult

    class Refused(
        val refusal: DatagramRefusal,
    ) : ReceiveResult
}

/** What a [DatagramLink.close] did. */
@InternalIoApi
sealed interface LinkClosed {
    data object Closed : LinkClosed

    /** Closing failed after releasing what it could: [refusal] says why. */
    class Failed(
        val refusal: DatagramRefusal,
    ) : LinkClosed
}
