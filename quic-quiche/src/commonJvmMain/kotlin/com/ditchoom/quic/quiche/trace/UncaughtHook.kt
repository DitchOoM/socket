package com.ditchoom.quic.quiche.trace

import kotlinx.coroutines.runBlocking

/** [ProcessEndHook] of a process that an uncaught exception ends: an Android app's. */
internal class UncaughtHook(
    private val handOn: suspend () -> Unit,
) {
    /** Takes the process's one place for such a handler, and calls the one that is there now after its own work. For good: called once. */
    fun set() {
        val before = Thread.getDefaultUncaughtExceptionHandler() ?: Thread.UncaughtExceptionHandler { _, _ -> }
        Thread.setDefaultUncaughtExceptionHandler { thread, failure ->
            try {
                runBlocking { handOn() }
            } finally {
                before.uncaughtException(thread, failure)
            }
        }
    }
}
