package com.ditchoom.sansio

import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test

/**
 * Who has the lane while a link comes up, model checked: an offline pass (on the thread that wakes it) and the link never have it at
 * the same time, the link always gets it, no pass runs after it did, and nothing submitted before is lost: a pass or the link sees it.
 */
class OfflineLaneModel {
    private val onTheLane = AtomicInteger()
    private val together = AtomicBoolean()
    private val submitted = AtomicInteger()
    private val seen = AtomicInteger()
    private val opened = AtomicInteger()

    private object StillClock : Clock {
        override fun now(): Nanos = Nanos(0)

        override suspend fun sleepUntil(time: Nanos) = Unit
    }

    private fun onIt(body: () -> Unit) {
        if (onTheLane.incrementAndGet() != 1) together.set(true)
        body()
        onTheLane.decrementAndGet()
    }

    private val lane =
        OfflineLane(InFlightTable(1, Interleave.None), OfflinePasses.AsNeeded) { _, _ ->
            onIt {
                if (opened.get() != 0) together.set(true)
                seen.set(submitted.get())
            }
            Due.Never
        }.also {
            it.begin(StillClock, EmptyCoroutineContext, SessionStore.None, LaneWake { })
            it.open()
        }

    @Operation
    fun submit() {
        submitted.incrementAndGet()
        lane.wake()
    }

    @Operation
    fun linkUp() =
        suspend { lane.await() }.startCoroutine(
            Continuation(EmptyCoroutineContext) {
                onIt {
                    opened.incrementAndGet()
                    seen.set(submitted.get())
                }
            },
        )

    @Operation
    fun verdict(): String {
        check(!together.get()) { "a pass and the link had the lane together" }
        check(opened.get() == 1) { "the link got the lane ${opened.get()} times" }
        return "the link has it"
    }

    @Operation
    fun allSeen(): String {
        check(!together.get()) { "two passes had the lane together" }
        check(seen.get() == submitted.get()) { "submitted ${submitted.get()}, a pass saw ${seen.get()}" }
        return "seen"
    }
}

class OfflineLaneLincheckTest {
    private fun options() = ModelCheckingOptions().iterations(0).invocationsPerIteration(10_000)

    @Test
    fun aLinkAndAPassNeverHaveTheLaneTogether() =
        options()
            .addCustomScenario {
                parallel {
                    thread { actor(OfflineLaneModel::submit) }
                    thread { actor(OfflineLaneModel::submit) }
                    thread { actor(OfflineLaneModel::linkUp) }
                }
                post { actor(OfflineLaneModel::verdict) }
            }.check(OfflineLaneModel::class.java)

    @Test
    fun aPassSeesEverythingSubmittedBeforeTheLaneRests() =
        options()
            .addCustomScenario {
                parallel {
                    thread {
                        actor(OfflineLaneModel::submit)
                        actor(OfflineLaneModel::submit)
                    }
                    thread { actor(OfflineLaneModel::submit) }
                }
                post { actor(OfflineLaneModel::allSeen) }
            }.check(OfflineLaneModel::class.java)
}
