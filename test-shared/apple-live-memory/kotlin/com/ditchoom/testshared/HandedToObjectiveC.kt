@file:OptIn(NativeRuntimeApi::class, ExperimentalNativeApi::class)

package com.ditchoom.testshared

import platform.darwin.dispatch_get_global_queue
import platform.darwin.dispatch_sync
import kotlin.concurrent.AtomicReference
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.ref.WeakReference
import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * A Kotlin lambda given to Objective-C, as by any call to Network.framework or a dispatch queue: its holder waits in the calling thread's
 * autorelease pool and keeps what the lambda captured. A thread whose turns end their pools lets it go; one that only ever waits never does.
 */
internal class HandedToObjectiveC {
    private class Captured {
        fun touch() = Unit
    }

    private val seen = AtomicReference<WeakReference<Captured>?>(null)

    /** On the thread under test. */
    fun handOver() {
        val captured = Captured()
        seen.value = WeakReference(captured)
        dispatch_sync(dispatch_get_global_queue(0, 0u)) { captured.touch() }
    }

    /** Any thread, after [handOver]: whether nothing keeps it any more. */
    fun isGone(): Boolean = checkNotNull(seen.value) { "nothing was handed over" }.isGone()

    /** Whether it goes by itself. */
    fun goes(): Boolean = goesInTime { seen.value?.isGone() == true }
}

/** Whether nothing keeps what this refers to, after a collection. */
internal fun WeakReference<*>.isGone(): Boolean {
    GC.collect()
    return get() == null
}

/** Whether [gone] comes true: the bound only ends a wait that would have no end. */
internal inline fun goesInTime(gone: () -> Boolean): Boolean {
    val began = TimeSource.Monotonic.markNow()
    while (began.elapsedNow() < GOES_WITHIN) if (gone()) return true
    return false
}

internal val GOES_WITHIN = 5.seconds
