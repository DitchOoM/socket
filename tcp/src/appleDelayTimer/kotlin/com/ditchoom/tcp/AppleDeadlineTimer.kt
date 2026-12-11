package com.ditchoom.tcp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.nanoseconds

/**
 * The deadlines of tvOS and watchOS TCP waits: one coroutine that sleeps in `delay` per wait. The targets whose waits run on
 * the loop's shared timer thread (macOS and iOS: `appleLoopTimer`) have `:transport-loop`, which has no tvOS or watchOS
 * target; these two keep the cost `withTimeout` had, and neither is benchmarked.
 */
internal object AppleDeadlineTimer : DeadlineTimer {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun arm(
        delayNanos: Long,
        action: Runnable,
    ): DisposableHandle {
        val sleeping =
            scope.launch {
                delay(delayNanos.nanoseconds)
                action.run()
            }
        return DisposableHandle { sleeping.cancel() }
    }
}
