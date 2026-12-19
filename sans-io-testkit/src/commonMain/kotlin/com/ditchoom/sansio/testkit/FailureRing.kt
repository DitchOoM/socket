@file:OptIn(ExperimentalSansIoApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.MiB
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Latest
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.Selection
import com.ditchoom.sansio.WhenFull
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The facts of the test that is running, kept in a ring and written only if the test fails. A test runner's listener
 * ([begin] at the test's start, [end] when it passed, [text] when it failed) owns the ring; a config the test opens
 * connections with joins it through its kit's `evidenced()`, which hands the config [Ring.On.layers] and [Ring.On.recorder] as one
 * `observe` call. The ring is a [Recorder] that drops the oldest facts, so a passing test pays for the facts it makes and
 * nothing is written for it. Off for a task that measures the production path (allocation and timing gates): no ring is begun
 * there, and [now] answers [Ring.Off].
 */
public object FailureRing {
    private val ring = AtomicReference<Ring>(Ring.Off)
    private val chosen = AtomicReference<Chosen>(Chosen.None)

    /** Which layers the ring keeps: set once by the runner's kit, which knows the layers its module has. */
    public fun keeping(layers: Selection) {
        chosen.store(Chosen.Of(layers))
    }

    /** Starts a ring for the test that begins now: 2 MiB of facts, the latest kept. Off until [keeping] named layers. */
    public fun begin() {
        ring.store(
            when (val layers = chosen.load()) {
                is Chosen.None -> Ring.Off
                is Chosen.Of -> Ring.On(layers.layers, Recorder(BUDGET, WhenFull.DropOldest))
            },
        )
    }

    /** The test passed or was skipped: the ring is given up unwritten. */
    public fun end() {
        ring.store(Ring.Off)
    }

    /** The ring of the running test. */
    public fun now(): Ring = ring.load()

    /** What the running test's ring holds, one line a fact, oldest first, each with its order and its time; [none] when it holds nothing. */
    public fun text(none: String = "no layer facts were recorded (the test opened no connection through an evidenced config)\n"): String =
        when (val now = ring.load()) {
            is Ring.Off -> none
            is Ring.On -> {
                val recording = now.recorder.recording()
                if (recording.all.isEmpty()) {
                    none
                } else {
                    buildString {
                        if (recording.droppedOldest > 0) append("# ${recording.droppedOldest} older facts were pushed out of the ring\n")
                        for (r in recording.all) {
                            append('#')
                                .append(r.seq)
                                .append(' ')
                                .append(r)
                                .append('\n')
                        }
                    }
                }
            }
        }

    private val BUDGET = 2.MiB
}

private sealed interface Chosen {
    data object None : Chosen

    class Of(
        val layers: Selection,
    ) : Chosen
}

/** Whether a test has a ring. */
public sealed interface Ring {
    /** No ring: the task measures the production path, or no kit named layers. */
    public data object Off : Ring

    /** [recorder] keeps what [layers] show of every config that joined. */
    public class On internal constructor(
        public val layers: Selection,
        public val recorder: Recorder<Latest>,
    ) : Ring
}
