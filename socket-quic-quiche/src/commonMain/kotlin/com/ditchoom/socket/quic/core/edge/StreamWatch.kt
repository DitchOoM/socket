@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.socket.quic.core.observe.Published
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * What a measurement counts of the streams' memory and waits: the capacity of each buffer a stream takes from its
 * connection's pool and gives back, and each send that parks for room. Nothing counts unless a test installs one.
 */
internal class StreamWatch(
    val taken: (Int) -> Unit,
    val returned: (Int) -> Unit,
    val parked: () -> Unit,
) {
    companion object {
        val Off = StreamWatch({}, {}, {})
    }
}

/** The watch every stream reports to: [StreamWatch.Off] unless a test installed one. */
@Published
internal object StreamWatching {
    private val watch = AtomicReference(StreamWatch.Off)

    fun install(now: StreamWatch) = watch.store(now)

    fun taken(buffer: PlatformBuffer) = watch.load().taken(buffer.capacity)

    fun returned(buffer: PlatformBuffer) = watch.load().returned(buffer.capacity)

    fun parked() = watch.load().parked()
}
