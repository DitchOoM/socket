@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.OneShot
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test

/**
 * [QuietTrim] with a reader and a writer whose buffers come back to one pool, the timer's thread and a close: whenever all of them are done, a
 * pool that keeps something has a timer that will ring, and a closed connection has none.
 */
class QuietTrimModel {
    private val kept = AtomicInteger()
    private val closed = AtomicInteger()
    private val ringing = AtomicReference<LaneWake>()

    private val clock =
        object : Clock {
            override fun now() = Nanos(0)

            override suspend fun sleepUntil(time: Nanos) = error("nobody sleeps here")

            override fun wakeAt(
                time: Nanos,
                on: CoroutineContext,
                wake: LaneWake,
            ): OneShot {
                ringing.set(wake)
                return OneShot { ringing.compareAndSet(wake, null) }
            }
        }

    private val trim = QuietTrim(WhenQuiet.GivesBack(clock, EmptyCoroutineContext)) { kept.set(0) }

    private fun givesBack() {
        kept.incrementAndGet()
        trim.cameBack()
    }

    @Operation(nonParallelGroup = "reader")
    fun readerGivesBack() = givesBack()

    @Operation(nonParallelGroup = "writer")
    fun writerGivesBack() = givesBack()

    @Operation(nonParallelGroup = "timer")
    fun rings() {
        val wake = ringing.getAndSet(null) ?: return
        wake.wake()
    }

    @Operation(runOnce = true)
    fun close() {
        closed.set(1)
        trim.close()
        kept.set(0)
    }

    @Validate
    fun whatIsKeptHasATimer() {
        if (closed.get() == 1) return check(ringing.get() == null) { "a closed connection has a timer" }
        check(kept.get() == 0 || ringing.get() != null) { "${kept.get()} buffers are kept and no timer will ring" }
    }
}

class QuietTrimLincheckTest {
    @Test
    fun whatAQuietConnectionKeepsIsAlwaysGivenBack() =
        ModelCheckingOptions()
            .iterations(0)
            .minimizeFailedScenario(false)
            .invocationsPerIteration(5_000)
            .addCustomScenario {
                initial { actor(QuietTrimModel::readerGivesBack) }
                parallel {
                    thread {
                        actor(QuietTrimModel::rings)
                        actor(QuietTrimModel::rings)
                    }
                    thread { actor(QuietTrimModel::readerGivesBack) }
                    thread { actor(QuietTrimModel::writerGivesBack) }
                }
            }.addCustomScenario {
                initial { actor(QuietTrimModel::readerGivesBack) }
                parallel {
                    thread { actor(QuietTrimModel::rings) }
                    thread { actor(QuietTrimModel::writerGivesBack) }
                    thread { actor(QuietTrimModel::close) }
                }
            }.check(QuietTrimModel::class.java)
}
