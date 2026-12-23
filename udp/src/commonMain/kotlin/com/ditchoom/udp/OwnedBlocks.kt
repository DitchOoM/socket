@file:OptIn(InternalSocketApi::class)

package com.ditchoom.udp

import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.Shutdown
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** How a socket's block ended. */
private enum class BlockEnding { Returned, Cancelled, Threw }

/**
 * Runs [block] as [value]'s block, for the socket [owned] holds: when it ends the socket ends. After a return, and after a cancel, it
 * ends gracefully (what is queued is sent first, within [Shutdown.Graceful]'s default limit); after a throw as the socket's own
 * `OnThrow` says, and the throw goes on to the caller. The end is not itself cancellable: the caller's cancel leaves the block, and
 * this waits for the end, and for the system to have the socket back, no longer than that limit.
 */
internal suspend fun <T, R> OwnedUdp.runBlock(
    value: T,
    block: suspend T.() -> R,
): R {
    var ending = BlockEnding.Cancelled
    try {
        return value.block().also { ending = BlockEnding.Returned }
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        ending = BlockEnding.Threw
        throw t
    } finally {
        when (ending) {
            BlockEnding.Returned, BlockEnding.Cancelled -> withContext(NonCancellable) { closeAlone(Shutdown.Graceful()) }
            BlockEnding.Threw -> threw()
        }
    }
}
