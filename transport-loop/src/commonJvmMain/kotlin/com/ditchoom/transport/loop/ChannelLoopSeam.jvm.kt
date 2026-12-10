package com.ditchoom.transport.loop

import kotlinx.coroutines.Runnable
import java.nio.channels.SelectableChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.util.function.Consumer

/** NIO's [SelectionKey]: interest and validity are the key's own. */
@InternalSocketLoopApi
actual class SeatKey internal constructor(
    internal val key: SelectionKey,
) {
    actual val isValid: Boolean get() = key.isValid

    actual var interest: Int
        get() = key.interestOps()
        set(value) {
            key.interestOps(value)
        }
}

/** NIO's selector: the seat's poller is the JDK stack's, one class, so the loop's calls into it stay direct. */
@InternalSocketLoopApi
actual typealias SeatPoller = SelectorPoller

@InternalSocketLoopApi
actual fun newSeatPoller(): SeatPoller = SelectorPoller(selectedKeysOfThisRuntime())

/** A daemon platform thread; never virtual, because `Selector.select()` pins its carrier. */
@InternalSocketLoopApi
actual class LoopThread actual constructor(
    name: String,
    body: Runnable,
) {
    private val thread = Thread(body, name).apply { isDaemon = true }

    actual fun start() = thread.start()

    actual val isCurrent: Boolean get() = Thread.currentThread() === thread
}

@InternalSocketLoopApi
actual fun monotonicNanos(): Long = System.nanoTime()

@InternalSocketLoopApi
actual fun hostSetting(name: String): HostSetting =
    when (val value = System.getProperty(name)) {
        null -> HostSetting.Unset
        else -> HostSetting.Set(value)
    }

@InternalSocketLoopApi
actual fun hostProcessors(): Int = Runtime.getRuntime().availableProcessors()

/** The key scan this runtime has: `Selector.select(Consumer)` where it exists (Android from API 33), else the key set. */
@InternalSocketLoopApi
fun selectedKeysOfThisRuntime(): SelectedKeys =
    if (Selector::class.java.methods.any { it.name == "select" && it.parameterTypes.contentEquals(arrayOf(Consumer::class.java)) }) {
        SelectedKeys.ByConsumer
    } else {
        SelectedKeys.BySet
    }

/** Loop thread. Seats a NIO [channel]; [ChannelLoop.attach] with the socket the JDK stack's poller reads it from. */
@InternalSocketLoopApi
fun ChannelLoop.attach(
    channel: SelectableChannel,
    ops: Int,
    seat: ChannelSeat,
): SeatKey = attach(SocketRef(channel), ops, seat)
