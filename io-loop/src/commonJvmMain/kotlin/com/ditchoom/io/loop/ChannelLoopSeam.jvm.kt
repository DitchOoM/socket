package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi
import kotlinx.coroutines.Runnable
import java.nio.channels.SelectableChannel
import java.nio.channels.SelectionKey

/** NIO's [SelectionKey]: interest and validity are the key's own. */
@InternalIoApi
actual class SeatKey internal constructor(
    internal val key: SelectionKey,
) {
    actual fun standing(): SeatStanding = if (key.isValid) SeatStanding.Seated else SeatStanding.Gone

    actual var interest: Int
        get() = key.interestOps()
        set(value) {
            key.interestOps(value)
        }

    actual val reports: Reports get() = Reports.WhileReady
}

/** NIO's selector: the seat's poller is the JDK stack's, one class, so the loop's calls into it stay direct. */
internal actual typealias SeatPoller = SelectorPoller

internal actual fun newSeatPoller(): SeatPoller = SelectorPoller(selectedKeysOfThisRuntime())

/** A daemon platform thread; never virtual, because `Selector.select()` pins its carrier. */
@InternalIoApi
actual class LoopThread actual constructor(
    name: String,
    body: Runnable,
) {
    private val thread = Thread(body, name).apply { isDaemon = true }

    actual fun start() = thread.start()

    actual fun isCurrent(): Boolean = Thread.currentThread() === thread
}

@InternalIoApi
actual fun monotonicNanos(): Long = System.nanoTime()

@InternalIoApi
actual fun hostSetting(name: String): HostSetting =
    when (val value = System.getProperty(name)) {
        null -> HostSetting.Unset
        else -> HostSetting.Set(value)
    }

internal actual fun hostProcessors(): Int = Runtime.getRuntime().availableProcessors()

/** One for two processors: with fewer, a thousand busy connections move a third fewer messages. */
internal actual fun loopsFor(processors: Int): Int = (processors / 2).coerceIn(1, 4)

/**
 * The key scan this runtime has: `Selector.select(Consumer)` on every JDK we run on (Java 11 and later) and on Android from
 * API 33, else the key set. One answer for the loops of every module; no lookup by name.
 */
@InternalIoApi
fun selectedKeysOfThisRuntime(): SelectedKeys = if (hasConsumerSelect()) SelectedKeys.ByConsumer else SelectedKeys.BySet

/** Whether `Selector.select(Consumer)` exists here: a compile-time fact of the platform's API level, not a lookup. */
internal expect fun hasConsumerSelect(): Boolean

/** Loop thread. Seats a NIO [channel]; [ChannelLoop.attach] with the socket the JDK stack's poller reads it from. */
@InternalIoApi
fun ChannelLoop.attach(
    channel: SelectableChannel,
    ops: Int,
    seat: ChannelSeat,
): SeatKey = attach(SocketRef(channel), ops, seat)
