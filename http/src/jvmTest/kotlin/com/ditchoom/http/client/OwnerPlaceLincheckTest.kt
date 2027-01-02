@file:OptIn(
    com.ditchoom.sansio.EngineApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
)

package com.ditchoom.http.client

import com.ditchoom.http.HttpUnfinished
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.shutdownReportOf
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * Two ends of one connection come at once (its owner's and its link's), over the real [OwnerPlace]. In every order one of them reports what was
 * left, and the owner hears that report, once.
 *
 * [PlaceBesideTheEndModel] is the control: the place in one word and the end in another. It must fail.
 */
abstract class OwnerPlaceModel {
    private val told = ConcurrentLinkedQueue<ShutdownReport>()

    protected abstract fun held(leave: (ShutdownReport) -> Unit)

    protected abstract fun over(report: () -> ShutdownReport): ShutdownReport

    protected fun place() = held { told.add(it) }

    @Operation(runOnce = true)
    fun itsOwnerEndsIt() = over { LEFT }.let { }

    @Operation(runOnce = true)
    fun itsLinkEnds() = over { LEFT }.let { }

    @Validate
    fun theOwnerHeardTheReport() {
        check(told.toList() == listOf(LEFT)) { "the owner heard $told and not what was left" }
    }

    private companion object {
        val LEFT = shutdownReportOf(HttpUnfinished(LinkNames.next("model"), UnfinishedWhy.Immediate, emptyList()))
    }
}

class RealOwnerPlaceModel : OwnerPlaceModel() {
    private val real = OwnerPlace()

    init {
        place()
    }

    override fun held(leave: (ShutdownReport) -> Unit) =
        real.held {
            leave(it)
            true
        }

    override fun over(report: () -> ShutdownReport): ShutdownReport = real.over(report)
}

/** The owner is ending, so it took the place and asks; the link's own end comes beside that, with nobody waiting for it. */
class LinkEndsAsItsOwnerAsksModel {
    private val left = shutdownReportOf(HttpUnfinished(LinkNames.next("model"), UnfinishedWhy.LimitReached, emptyList()))
    private val answered = AtomicReference<ShutdownReport>()
    private val real = OwnerPlace().apply { held { false } }

    @Operation(runOnce = true)
    fun itsOwnerAsks() = answered.set(real.over { left })

    @Operation(runOnce = true)
    fun itsLinkEnds() = real.overAlone { left }

    @Validate
    fun theOwnerWasAnswered() {
        check(answered.get() === left) { "the owner was answered ${answered.get()}" }
        check(
            real.over {
                ShutdownReport.Clean.Confirmed
            } === left,
        ) { "a later end must tell the first one's report again, not a claim of its own" }
    }
}

/** The owner took the connection and asks for its end; the app's close comes at once. Both get the one report, and the leave is not heard (the owner's ask is). */
class AppCloseAsTheOwnerAsksModel {
    private val left = shutdownReportOf(HttpUnfinished(LinkNames.next("model"), UnfinishedWhy.Immediate, emptyList()))
    private val heard = ConcurrentLinkedQueue<ShutdownReport>()
    private val byOwner = AtomicReference<ShutdownReport>()
    private val byApp = AtomicReference<ShutdownReport>()
    private val real =
        OwnerPlace().apply {
            held {
                heard.add(it)
                false
            }
        }

    @Operation(runOnce = true)
    fun itsOwnerAsks() = byOwner.set(real.over { left })

    @Operation(runOnce = true)
    fun itsAppCloses() = byApp.set(real.over { ShutdownReport.Clean.Confirmed })

    @Validate
    fun bothHeardTheFirstReport() {
        check(byOwner.get() === byApp.get()) { "the owner was answered ${byOwner.get()} and the app ${byApp.get()}" }
        check(real.over { ShutdownReport.Clean.Confirmed } === byOwner.get()) { "a third end told another report" }
    }
}

class PlaceBesideTheEndModel : OwnerPlaceModel() {
    private val nobody: (ShutdownReport) -> Unit = {}
    private val leaves = AtomicReference(nobody)
    private val finished = AtomicBoolean()

    init {
        place()
    }

    override fun held(leave: (ShutdownReport) -> Unit) = leaves.set(leave)

    override fun over(report: () -> ShutdownReport): ShutdownReport {
        val leave = leaves.getAndSet(nobody)
        val end = if (finished.compareAndSet(false, true)) report() else ShutdownReport.Clean.Confirmed
        leave(end)
        return end
    }
}

/** The place comes as the connection ends. */
class LatePlaceModel {
    private val real = OwnerPlace()
    private val told = ConcurrentLinkedQueue<ShutdownReport>()

    @Operation(runOnce = true)
    fun itHasItsPlace() = real.held { told.add(it) }

    @Operation(runOnce = true)
    fun itsLinkEnds() = real.over { ShutdownReport.Clean.Confirmed }.let { }

    @Validate
    fun itLeftItsPlaceOnce() {
        check(told.size == 1 && !real.isHeld()) { "a connection that is over left its place ${told.size} times" }
    }
}

private fun options() = ModelCheckingOptions().iterations(0).invocationsPerIteration(3_000)

private fun twoEnds() =
    options().addCustomScenario {
        parallel {
            thread { actor(OwnerPlaceModel::itsOwnerEndsIt) }
            thread { actor(OwnerPlaceModel::itsLinkEnds) }
        }
    }

class OwnerPlaceLincheckTest {
    @Test
    fun ofTwoEndsTheOwnerHearsTheOneThatReports() = twoEnds().check(RealOwnerPlaceModel::class.java)

    @Test
    fun anOwnerThatAsksIsToldWhatTheLinksOwnEndLeft() =
        options()
            .addCustomScenario {
                parallel {
                    thread { actor(LinkEndsAsItsOwnerAsksModel::itsOwnerAsks) }
                    thread { actor(LinkEndsAsItsOwnerAsksModel::itsLinkEnds) }
                }
            }.check(LinkEndsAsItsOwnerAsksModel::class.java)

    @Test
    fun anAppCloseBesideTheOwnersAskTellsTheSameReport() =
        options()
            .addCustomScenario {
                parallel {
                    thread { actor(AppCloseAsTheOwnerAsksModel::itsOwnerAsks) }
                    thread { actor(AppCloseAsTheOwnerAsksModel::itsAppCloses) }
                }
            }.check(AppCloseAsTheOwnerAsksModel::class.java)

    @Test
    fun aPlaceThatComesAfterTheEndIsLeft() =
        options()
            .addCustomScenario {
                parallel {
                    thread { actor(LatePlaceModel::itHasItsPlace) }
                    thread { actor(LatePlaceModel::itsLinkEnds) }
                }
            }.check(LatePlaceModel::class.java)
}

class PlaceBesideTheEndLincheckTest {
    @Test
    fun aReportTheOwnerDoesNotHearIsCaught() {
        val found = assertFailsWith<LincheckAssertionError> { twoEnds().check(PlaceBesideTheEndModel::class.java) }
        assertContains(found.stackTraceToString(), "and not what was left")
    }
}
