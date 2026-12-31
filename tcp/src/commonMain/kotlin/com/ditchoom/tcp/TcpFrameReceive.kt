@file:OptIn(InternalSocketApi::class, InternalIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.ReadsGiven
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.SendFailed
import com.ditchoom.outcome.Value
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.Runnable

/** What [receiveFrames] came to. */
sealed interface TcpReceiving {
    /** The handler is called for every frame from here on. */
    data object Receiving : TcpReceiving

    sealed interface NotReceiving : TcpReceiving {
        /** A read or another receiver has the connection: a connection has one reader at a time. */
        data object AlreadyReading : NotReceiving

        /**
         * A reply codec named in the call can state a maximum larger than [cap], the most a connection's reply buffer ever holds:
         * refused here, not found out by a send later.
         */
        @Value
        class ReplyTooLarge(
            val codecMax: ByteCount,
            val cap: ByteCount,
        ) : NotReceiving

        /** The connection gives no more, as [end] says. */
        @Value
        class Ended(
            val end: End,
        ) : NotReceiving
    }
}

/**
 * A connection that can run a [FrameFeed] on its own thread, with the pass's replies sent by [ReplyNow]. The JVM's seat does.
 */
@InternalSocketApi
interface LoopReceivable {
    /** Installs [receiver] in the place of the reads, which gave [given]: what [receiveFrames] answers. Never suspends; any thread. */
    fun installOnLoop(
        receiver: FrameFeed<*>,
        given: ReadsGiven,
    ): TcpReceiving

    /** The connection's side of a feed: what the feed asks of the connection's thread. */
    val port: FeedPort
}

/**
 * What a [FrameFeed] asks of the connection that runs it on its own thread. The feed calls these from the connection's thread
 * and from the threads a suspended handler resumed on.
 */
@InternalSocketApi
@MustUseReturnValues
interface FeedPort : ReplyNow {
    /** Any thread: the connection reads again for a feed that stopped reading (it had a backlog, or a handler suspended). */
    fun resumeReading()

    /** Any thread: a chunk the feed kept ([ChunkUse.Kept]) goes back to the connection's pool, on the connection's thread. */
    fun giveBack(chunk: PlatformBuffer)

    /** Whether the calling thread is the connection's own thread. */
    fun onLoopThread(): Boolean

    /** Any thread: [block] runs on the connection's thread, in a turn of its own (never inside the call that asked). */
    fun runOnLoop(block: Runnable)

    /**
     * Writes [queued] (when there is any) and then all of [bytes], in order, in one gather where the connection can make one, and
     * answers once the socket took every byte of both, or why it did not: [bytes] is the caller's memory, read in place, never
     * copied. Answers without suspending when the socket takes them at once.
     */
    suspend fun write(
        queued: PlatformBuffer?,
        bytes: ReadBuffer,
    ): Outcome<Unit, SendFailed>
}

/** What came of the replies [ReplyNow.sendNow] took on: exactly one of the two is told, once nothing reads their memory any more. */
@InternalSocketApi
interface RepliesOut {
    fun sent()

    fun notSent(why: Failure)
}

/**
 * The loop thread's way to send without suspending: [sendNow] writes all of [bytes] at once when the socket takes them (answers true, and
 * tells [out] nothing), or else takes them on or fails (answers false) and tells [out] which, from any thread, at the latest when it is done.
 */
@InternalSocketApi
interface ReplyNow {
    fun sendNow(
        bytes: PlatformBuffer,
        out: RepliesOut,
    ): Boolean
}

/**
 * The most a connection's reply buffer grows to by default. The buffer starts small and follows what the connection's replies need,
 * so this is a ceiling on memory per connection, not what a connection holds.
 */
val DEFAULT_REPLY_CAP: ByteCount = 64.KiB

/** What the connection's thread does after [FrameFeed.onChunk]. */
@InternalSocketApi
enum class ChunkUse {
    /** Read on; the chunk is the connection's again. */
    Read,

    /** Stop reading until the feed resumes it; the chunk is the connection's again. */
    Pause,

    /**
     * Stop reading, and the feed keeps the chunk: a handler that suspended still reads it. The feed hands it back through
     * [KeptChunks] when it is done with it, and then resumes reading.
     */
    Kept,
}

/** Takes back a chunk the feed kept ([ChunkUse.Kept]). Any thread; the connection gives it back on its own. */
@InternalSocketApi
fun interface KeptChunks {
    fun giveBack(chunk: PlatformBuffer)
}
