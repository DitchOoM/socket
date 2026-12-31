@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.SendFailed
import kotlinx.coroutines.Runnable

/**
 * The connection's side of a [com.ditchoom.tcp.FrameFeed] for a test that is the connection's thread itself: which thread is
 * "the loop" is the test's own flag, work posted to the loop waits in [posted] until the test runs it, and a write of a big reply
 * is [onWrite].
 */
internal class TestFeedPort(
    private val onLoop: () -> Boolean = { false },
    private val send: (PlatformBuffer, RepliesOut) -> Boolean = { _, _ -> true },
    private val resumed: () -> Unit = {},
    private val givenBack: (PlatformBuffer) -> Unit = {},
) : FeedPort {
    /** Work the feed asked the connection's thread to run. */
    val posted = ArrayList<Runnable>()

    /** What the feed wrote as a big reply: the queued bytes' size (or -1 for none) and the caller's own buffer. */
    val writes = ArrayList<Pair<Int, ReadBuffer>>()

    var onWrite: suspend (PlatformBuffer?, ReadBuffer) -> Outcome<Unit, SendFailed> = { _, _ -> Outcome.Ok }

    override fun resumeReading() = resumed()

    override fun giveBack(chunk: PlatformBuffer) = givenBack(chunk)

    override fun onLoopThread(): Boolean = onLoop()

    override fun runOnLoop(block: Runnable) {
        posted += block
    }

    override fun sendNow(
        bytes: PlatformBuffer,
        out: RepliesOut,
    ): Boolean = send(bytes, out)

    override suspend fun write(
        queued: PlatformBuffer?,
        bytes: ReadBuffer,
    ): Outcome<Unit, SendFailed> {
        writes += (queued?.remaining() ?: -1) to bytes
        return onWrite(queued, bytes)
    }
}
