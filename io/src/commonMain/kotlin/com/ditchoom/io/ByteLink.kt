@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo

/**
 * One dialed link as the pump drives it: an ordered byte stream in each direction. A socket module adapts its own
 * stream to this (a `TcpConnection`, a QUIC stream) and hands it to [drive]; the pump does the rest.
 *
 * The pump calls [read] from one coroutine and [write]/[finish] from another, each one call at a time; [stop] and
 * [abort] from its lane; [close] once, last, after every other call returned.
 */
@EngineApi
interface ByteLink {
    /** What this link offers its session. */
    val info: LinkInfo

    /**
     * Reads the next bytes into [into], from its position up to its limit (at least one byte of room), and tells [to]
     * exactly once: how many bytes it wrote, that the peer finished its direction, or how the link ended.
     */
    suspend fun read(
        into: WriteBuffer,
        to: LinkReads,
    )

    /**
     * Whether [read] with a [ReadRoom] can wait for bytes holding no buffer, taking one from the room only once they are there. A link
     * that cannot (io_uring and NIO2 post the buffer with the read, Network.framework and Node deliver into one handed over first) leaves
     * this `false`: its [read] takes the room's buffer up front, so a waiting read there holds one pooled chunk, the least that is safe.
     */
    val readsWithoutBuffer: Boolean get() = false

    /**
     * [read] with the buffer taken from [room] when the link needs it: at once by default, or, for a link whose
     * [readsWithoutBuffer] is `true`, only once bytes are there to copy.
     */
    suspend fun read(
        room: ReadRoom,
        to: LinkReads,
    ): Unit = read(room.take(), to)

    /**
     * Writes every byte of [portion], in order, then tells [to] once: written, or how the link ended. The segments
     * are the caller's only until [to] is told: the lane frees the views and runs behind them at that point, so a link that tells
     * [to] while the system still reads the memory (an early completion) copies it first.
     *
     * A write is one [Portion], never a whole body: it is what the link's progress is counted by, so no write may be larger than
     * what a peer that still takes bytes takes in a moment.
     */
    suspend fun write(
        portion: Portion,
        to: LinkWrites,
    )

    /**
     * The owner of memory in [portion], the write under way, wants it back, and does not wait for the peer to take the bytes. [LetGo.Now]:
     * this link reads nothing of [portion]'s memory from the return on, whatever the peer does, and sends what is left from a copy of its
     * own; [write] tells its [LinkWrites] as ever. [LetGo.WithTheWrite]: it reads the memory until the write is over, so the pump keeps it
     * until then, and so does the call that lent it, cancelled or past its bound: until the peer took the bytes or the link ended, with no
     * limit of its own. A link that says nothing here says that. Called while [write] waits, from another coroutine, never twice at once.
     * A throw ends the link, as one of [write] does.
     */
    suspend fun letGo(portion: Portion): LetGo = LetGo.WithTheWrite

    /** Ends our direction after everything written (FIN where the link can half-close). Tells [to] once. */
    suspend fun finish(to: LinkWrites)

    /** The machine reads no more: tells the peer with [code] where the link can (STOP_SENDING). Never suspends. */
    fun stop(code: EndCode)

    /** The machine tore the stream down with [code]: reset both directions where the link can, else close. */
    suspend fun abort(code: EndCode)

    /** Releases the link. Called once, last; a read or write still waiting ends. */
    suspend fun close()
}

/** From when on a link reads nothing of a write's memory ([ByteLink.letGo]). */
@EngineApi
enum class LetGo {
    /** From now on. */
    Now,

    /** From the end of the write on. */
    WithTheWrite,
}

/** Where a [ByteLink.read] reports. Exactly one call per read. */
@EngineApi
interface LinkReads {
    fun bytes(count: Int)

    fun finished()

    fun ended(end: End)
}

/** Where a [ByteLink.write] or [ByteLink.finish] reports. Exactly one call per write. */
@EngineApi
interface LinkWrites {
    fun written()

    fun ended(end: End)
}

/** Where a [ByteLink.read] gets its buffer, so a link that can wait without one asks for it only when it has bytes. The idle chunk memory of such a link goes back on the lane's own idle timer. */
@EngineApi
interface ReadRoom {
    /** The buffer to read into, from its position up to its limit. Once per read. */
    fun take(): WriteBuffer
}

/** A [ReadRoom] whose buffer is already there: a link reads into it as it always did. */
@InternalIoApi
class ReadRoomOf(
    private val buffer: WriteBuffer,
) : ReadRoom {
    override fun take(): WriteBuffer = buffer
}
