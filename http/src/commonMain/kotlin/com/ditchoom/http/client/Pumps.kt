@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.io.ownWork
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/**
 * A dispatcher that places each connection on one of its threads, the connection's for life: [HttpSettings.Default]'s
 * on the JVM and Android. Connections pinned to one thread take turns on it, so a turn that blocks holds up every
 * connection pinned there, and none pinned elsewhere.
 */
internal interface PinnedPumps {
    /** The thread the next connection is pumped on. */
    fun pin(): CoroutineDispatcher
}

/** [HttpSettings.Default]'s dispatcher: [PinnedPumps] where the platform has threads to pin, else `Dispatchers.Default`. */
internal expect fun defaultPump(): CoroutineDispatcher

/**
 * Where one connection is pumped. On [PinnedPumps], the thread it pins. On any other dispatcher, a view of it that runs
 * one task at a time: the pump's coroutines (the lane, the reader, the writer) hand work to each other several times a
 * request, and on a view a hand-off made while it runs is queued behind it instead of waking another of the
 * dispatcher's threads (on `Dispatchers.Default` that wake, and the worker it starts spinning, was half of a request's
 * CPU, and most of it at 64 calls at once). Unconfined already runs inline, and has no view. A view of a closed executor does not
 * refuse its work: kotlinx runs it on `Dispatchers.IO` (see `startOwed`), so the dispatcher is closed after its connections ended.
 */
internal fun pumpOf(dispatcher: CoroutineDispatcher): CoroutineDispatcher =
    when {
        dispatcher is PinnedPumps -> dispatcher.pin()
        dispatcher === Dispatchers.Unconfined -> dispatcher
        else -> dispatcher.limitedParallelism(1)
    }

/** Where a call made on a main thread decodes: never a pump thread, where a long decode would hold up its connections. */
internal fun workOf(dispatcher: CoroutineDispatcher): CoroutineDispatcher = if (dispatcher is PinnedPumps) ownWork else dispatcher
