package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds

/**
 * Stands for another test class whose coroutine is still running in the same JVM and takes a run of the process's pool while a
 * window of [TapWindow] is open: the proof that such a run is told as foreign. Never used by a test that does not plant.
 */
internal class AnotherTestsStillRunning {
    /** Where the run the coroutine took is held, so nothing frees it. */
    val held = CopyOnWriteArrayList<Any>()

    /** A coroutine of this class, on a dispatcher thread of its own, that takes one run of the process's pool and keeps it. */
    fun leakOneIn(scope: CoroutineScope): Job =
        scope.launch(Dispatchers.Default) {
            delay(1.milliseconds)
            held += BufferPool.io.allocate(PLANTED_BYTES.bytes)
        }

    private companion object {
        const val PLANTED_BYTES = 200
    }
}
