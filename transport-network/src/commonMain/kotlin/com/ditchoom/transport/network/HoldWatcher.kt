@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport.network

import com.ditchoom.network.NetworkKind
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.after
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.time.Duration

/** How long a hold is watched for its end. */
@EngineApi
sealed interface HoldWait {
    /** For as long as the application keeps it. */
    data object WhileKept : HoldWait

    /** The claim is looked at again once [limit] has passed. */
    @Value
    class AtMost(
        val limit: Duration,
    ) : HoldWait
}

/** Who has [StandbyClaims] looked at again when what it holds changes. [HoldWatcherOn] does, in coroutines; a test does it by hand. */
@EngineApi
interface HoldWatcher {
    /** From now until [leave] each change of what [hold] attaches wakes the protocol, and so does the end of [wait]. Watched again, only the new [wait] counts. */
    fun watch(
        hold: StandbyHold<*>,
        wait: HoldWait,
    )

    /** Nothing about [hold] wakes the protocol any more. */
    fun leave(hold: StandbyHold<*>)
}

/**
 * Watches holds in [scope], and calls [wake] for the protocol to look at its [StandbyClaims] again: on the coroutine of the watch, so [wake]
 * hands over and does not decide. Called where the claims are, one call at a time. [clock] is the claims' own.
 */
@EngineApi
@ExperimentalSansIoApi
class HoldWatcherOn(
    private val scope: CoroutineScope,
    private val clock: Clock = SleeplessClock,
    private val wake: () -> Unit,
) : HoldWatcher {
    private val watching = HashMap<StandbyHold<NetworkKind.Radio>, Job>()

    override fun watch(
        hold: StandbyHold<*>,
        wait: HoldWait,
    ) {
        leave(hold)
        watching[hold] =
            scope.launch {
                when (wait) {
                    is HoldWait.WhileKept -> Unit
                    is HoldWait.AtMost ->
                        launch {
                            clock.sleepUntil(clock.now().after(wait.limit))
                            wake()
                        }
                }
                hold.changes.collect { wake() }
            }
    }

    override fun leave(hold: StandbyHold<*>) {
        watching.remove(hold)?.cancel()
    }
}
