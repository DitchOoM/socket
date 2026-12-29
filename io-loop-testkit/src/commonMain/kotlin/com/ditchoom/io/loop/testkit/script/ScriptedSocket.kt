package com.ditchoom.io.loop.testkit.script

import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.testkit.opaqueRef

/** What a peer's bytes say. Only the bytes a reader looks at are put; the others are whatever the buffer held. */
fun interface PeerBytes {
    /** Puts the bytes that matter among the [count] from the peer's [from]th on, each at its place in the read. */
    fun put(
        from: Long,
        count: Int,
        into: (at: Int, byte: Byte) -> Unit,
    )

    companion object {
        /** Nobody looks at any. */
        val Unread: PeerBytes = PeerBytes { _, _, _ -> }

        /** Frames of [size] bytes that begin with their length, in four bytes, most significant first. */
        fun frames(size: Int): PeerBytes =
            PeerBytes { from, count, into ->
                var frame = from / size * size
                while (frame < from + count) {
                    for (i in 0 until LENGTH_BYTES) {
                        val at = frame + i - from
                        if (at in 0 until count) into(at.toInt(), (size ushr ((LENGTH_BYTES - 1 - i) * Byte.SIZE_BITS)).toByte())
                    }
                    frame += size
                }
            }

        private const val LENGTH_BYTES = 4
    }
}

/**
 * One socket of a [ScriptedSystem]: what waits to be read, what room there is to write, how much one call moves and which calls fail are the
 * script's. A call that finds nothing, or no room, moves 0 bytes, as one that answers EAGAIN.
 */
class ScriptedSocket internal constructor(
    private val system: ScriptedSystem,
    val id: Int,
) {
    /** What a poller is told to watch: for one that takes any handle ([ScriptedPoller]). */
    val ref: SocketRef = opaqueRef()

    private enum class Peer { SendsSome, SendsWithoutEnd }

    private var peer = Peer.SendsSome
    private var waiting = 0L
    private var given = 0L
    private var spurious = Spurious.No
    private val failures = ArrayDeque<RuntimeException>()

    private enum class Spurious { No, Once }

    /** The most one read gives, and one write takes. */
    var mostPerRead: Long = Long.MAX_VALUE
    var mostPerWrite: Long = Long.MAX_VALUE

    /** How many bytes the socket takes until [makeRoom]. */
    var room: Long = Long.MAX_VALUE
        private set

    var peerBytes: PeerBytes = PeerBytes.Unread

    /** Bytes read and written so far. */
    val taken: Long get() = given
    var written: Long = 0L
        private set

    /** When it last became ready, or was last reported: a poller's order. */
    internal var stamp = 0

    val readable: Boolean get() = waiting > 0 || peer == Peer.SendsWithoutEnd || spurious == Spurious.Once || failures.isNotEmpty()
    val writable: Boolean get() = room > 0

    /** [bytes] came from the peer. */
    fun arrive(bytes: Long) {
        if (!readable) stamp = system.stamp()
        if (waiting == 0L && peer == Peer.SendsSome) system.asked(this)
        waiting += bytes
    }

    /** The peer sends faster than anybody reads, from now on. */
    fun flood() {
        if (!readable) stamp = system.stamp()
        peer = Peer.SendsWithoutEnd
    }

    fun floodEnds() {
        peer = Peer.SendsSome
    }

    /** The next wait reports it readable although nothing is there. */
    fun wakeForNothing() {
        stamp = system.stamp()
        spurious = Spurious.Once
    }

    /** The next read throws [failure]. */
    fun failNextRead(failure: RuntimeException) {
        failures += failure
    }

    /** It takes [bytes] more, and no more than that. */
    fun roomFor(bytes: Long) {
        room = bytes
    }

    fun makeRoom(bytes: Long) {
        if (room == 0L) stamp = system.stamp()
        room = if (room > Long.MAX_VALUE - bytes) Long.MAX_VALUE else room + bytes
    }

    /** One read into [most] bytes of room: how many came. They are [peerBytes] from [taken] on, as it was before. */
    fun read(most: Long): Long {
        spurious = Spurious.No
        val failure = failures.removeFirstOrNull()
        if (failure != null) {
            system.called(SystemCall.Read, id)
            throw failure
        }
        val there = if (peer == Peer.SendsWithoutEnd) Long.MAX_VALUE else waiting
        val moved = minOf(most, there, mostPerRead)
        given += moved
        if (peer == Peer.SendsSome) waiting -= moved
        if (moved > 0) system.served(this)
        system.called(SystemCall.Read, id, moved)
        return moved
    }

    /** One write of [bytes]; how many the socket took. */
    fun write(bytes: Long): Long {
        val moved = minOf(bytes, room, mostPerWrite)
        if (room != Long.MAX_VALUE) room -= moved
        written += moved
        system.called(SystemCall.Write, id, moved)
        return moved
    }
}
