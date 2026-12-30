package com.ditchoom.testkit

import com.ditchoom.network.InternalNetworkApi
import com.ditchoom.network.MonitorCapability
import com.ditchoom.network.MonitorMechanism
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.NetworkObservation
import com.ditchoom.network.NetworkState
import com.ditchoom.network.ObservationRelay
import com.ditchoom.network.ReachResolution
import com.ditchoom.network.permits
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.time.Duration

/**
 * A [NetworkMonitor] that reports a fixed [NetworkMonitorScript] instead of observing a real platform —
 * the deterministic way to drive network-dependent behaviour (QUIC auto-migration, transport-fallback
 * backoff resets, ICE restarts in `../webrtc`) without a physical Wi-Fi↔cellular switch. For tests.
 *
 * The monitor starts at the script's [initialState][NetworkMonitorScript.initialState] and stays there
 * until [play] is invoked; [play] then advances [state] at each scheduled offset by [delay]-ing the
 * caller's coroutine. Under `kotlinx-coroutines-test` that is **virtual time**, so a full flap timeline
 * resolves instantly and identically every run — the hermetic auto-migration trigger.
 *
 * It reports the script's declared [NetworkMonitorScript.capability] verbatim, and the script validated
 * every one of its states against that capability at construction ([ReachResolution.permits]). So this
 * fake cannot emit a state the monitor it stands in for could not have produced — a consumer test is
 * always written against a legal timeline, which is the whole reason the capability lives on the script
 * rather than being passed in here.
 *
 * This reports its scripted mechanism even when that is [MonitorMechanism.PlatformSignalled], which is
 * what lets a consumer that gates a feature on reactivity (`../webrtc`'s
 * `IceRestartPolicy.OnNetworkChange`) be exercised at all: a [MonitorMechanism.Polled] or
 * [MonitorMechanism.Static] answer would make the feature-under-test disable itself and the scripted
 * timeline would prove nothing.
 *
 * Wire it exactly like a real monitor. Subscribe collectors first, then start playback, so no early
 * transition is missed:
 * ```
 * val monitor = ScriptedNetworkMonitor(script)
 * scope.launch { conn.state.collect { … } }   // subscribe
 * runCurrent()
 * val playback = monitor.playIn(scope)         // drive the timeline
 * ```
 */
@OptIn(InternalNetworkApi::class)
class ScriptedNetworkMonitor(
    /** The timeline this monitor plays. Its initial state is what the monitor reports before [play]. */
    val script: NetworkMonitorScript,
) : NetworkMonitor {
    private val stateFlow = MutableStateFlow(script.initialState)
    override val state: StateFlow<NetworkState> = stateFlow.asStateFlow()

    /**
     * One bump per transition *applied*, exactly as a platform monitor bumps once per OS callback —
     * including a transition to the state already published, which the [state] flow de-dupes away. A
     * script that repeats a state therefore models real platform chatter (the callback burst a weak
     * radio produces before any rung changes), and a consumer's density logic can be exercised under
     * virtual time.
     *
     * A transition carrying a [NetworkMonitorScript.Transition.droppedBefore] bumps it by
     * `droppedBefore + 1` — not because playback counts twice, but because it *jumps the sequence*
     * ([ObservationRelay.recordAfterGap]) and this count is assigned from that sequence. So a replayed
     * lossy ride reports the density the platform produced (every observation, lost ones included) while
     * its [observations] stream carries only the survivors, exactly as the original capture did.
     */
    private val observationRelay = ObservationRelay(stateFlow)
    override val observationCount: StateFlow<Long> = observationRelay.count

    /**
     * Every applied transition, repeats included — so a script round-trips. Without this override the
     * inherited default would de-dupe the repeats back out (it is derived from [state]), and re-recording
     * a replayed ride would silently lose exactly the chatter the script was written to carry. Scripted
     * gaps round-trip through here too: the sequences these emissions carry are the jumped ones, so a
     * recorder re-measures the same [NetworkMonitorScript.Transition.droppedBefore] back out of them.
     */
    override val observations: Flow<NetworkObservation> = observationRelay.observations

    /** The script's declared capability, reported verbatim — every scripted state was checked against it. */
    override val capability: MonitorCapability = script.capability

    /**
     * Plays [script] to completion on the calling coroutine, suspending between transitions with [delay]
     * (virtual time under `runTest`). Returns once the last transition has fired; a script with no
     * transitions returns immediately. Cancelling the caller stops playback at whatever state was last
     * applied. Calling [play] again re-runs the timeline (StateFlow de-dupes the repeated values;
     * [observationCount] keeps counting, as a real monitor's would).
     *
     * Sequential re-runs are supported; overlapping ones are not. Two [play] calls in flight at once
     * interleave their recordings into one relay whose sequence stamping assumes a single platform
     * callback thread, so the timeline a consumer sees belongs to neither pass.
     */
    suspend fun play() {
        var elapsed = Duration.ZERO
        for (transition in script.transitions) {
            val wait = transition.at - elapsed
            if (wait > Duration.ZERO) delay(wait)
            elapsed = transition.at
            // recordAfterGap, not record: a scripted gap has to jump the sequence, or the replayed
            // stream comes out contiguous and a re-recording of it carries no gap at all.
            observationRelay.recordAfterGap(transition.state, transition.droppedBefore)
        }
    }

    /**
     * Moves the monitor to [state] now, as one more platform observation: how a test network changes it on a call instead of
     * on a script's clock.
     *
     * @throws IllegalArgumentException when the script's capability could not have produced [state].
     */
    fun set(state: NetworkState) {
        require(script.capability.resolution.permits(state)) {
            "state $state is not producible by a monitor declaring ${script.capability.resolution}"
        }
        observationRelay.recordAfterGap(state, 0)
    }

    /** Convenience: [launch][CoroutineScope.launch]es [play] in [scope] and returns the [Job]. */
    fun playIn(scope: CoroutineScope): Job = scope.launch { play() }

    /** Nothing to release — the fake owns no platform resources. Idempotent. */
    override fun close() {}
}
