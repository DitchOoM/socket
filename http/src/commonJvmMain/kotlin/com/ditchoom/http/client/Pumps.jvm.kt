package com.ditchoom.http.client

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.asCoroutineDispatcher
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

internal actual fun defaultPump(): CoroutineDispatcher = Pumps.shared

/**
 * [lanes] pump threads, each connection pinned to the next in turn. A thread starts with its first task and exits after
 * [idle] without a task or a timer, so a process with no connections has none (an open [Http] with idle connections
 * keeps one, for its reaper's timer); daemon threads, so they never hold a process open. Handing a task to a lane never
 * blocks (an unbounded queue): main-thread safe. Connections pinned to one lane take turns on its thread: one whose
 * turn blocks holds up the others there, and no connection on another lane.
 */
internal class Pumps(
    lanes: Int,
    private val idle: Duration = IDLE,
    private val name: String = "http-pump",
) : CoroutineDispatcher(),
    PinnedPumps {
    private val lanes = Array(lanes) { lane(it) }
    private val next = AtomicInt(0)

    override fun pin(): CoroutineDispatcher = lanes[(next.fetchAndIncrement() and Int.MAX_VALUE) % lanes.size]

    /** A task given to the pumps as a dispatcher (not a pinned connection's): the next lane in turn runs it. */
    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) = pin().dispatch(context, block)

    override fun toString(): String = "HttpPumps(${lanes.size})"

    private fun lane(index: Int): CoroutineDispatcher {
        val threads = ThreadFactory { task -> Thread(task, "$name-$index").apply { isDaemon = true } }
        // One thread, none while idle (its core thread times out). Scheduled, so a pumped connection's timers run on its
        // own thread rather than through kotlinx's shared timer thread and back.
        val executor = ScheduledThreadPoolExecutor(1, threads)
        executor.setKeepAliveTime(idle.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        executor.allowCoreThreadTimeOut(true)
        executor.removeOnCancelPolicy = true
        return executor.asCoroutineDispatcher()
    }

    companion object {
        val IDLE: Duration = 30.seconds

        /** Half the processors, 1 to 4: a request's pump work is short, and few lanes keep its hand-offs on one thread. */
        val shared: Pumps by lazy { Pumps((Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)) }
    }
}
