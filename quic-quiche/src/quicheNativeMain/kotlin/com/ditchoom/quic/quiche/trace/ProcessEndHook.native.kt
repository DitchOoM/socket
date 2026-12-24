@file:OptIn(ExperimentalNativeApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.trace

import kotlinx.coroutines.runBlocking
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.experimental.ExperimentalNativeApi

/** An uncaught exception ends the process. */
internal actual class ProcessEndHook actual constructor(
    handOn: suspend () -> Unit,
) {
    private val before = AtomicReference<ReportUnhandledExceptionHook?>(null)

    private val ours: ReportUnhandledExceptionHook = { failure ->
        try {
            runBlocking { handOn() }
        } finally {
            before.load()?.invoke(failure) ?: terminateWithUnhandledException(failure)
        }
    }

    init {
        beforeTheAppIsStopped(handOn)
    }

    /** The hook that was there is the one this takes the place of, in one step: none that another library sets just now is passed over. */
    actual fun set() = before.store(setUnhandledExceptionHook(ours))
}

/** Has [handOn] run as the system tells the app that it may stop it, where a system does. */
internal expect fun beforeTheAppIsStopped(handOn: suspend () -> Unit)
