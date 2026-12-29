@file:OptIn(
    com.ditchoom.http.InternalHttpApi::class,
    com.ditchoom.http.ExperimentalHttpApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.http.h3

import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Nanos
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * What the streams of one connection count together, each on its own coroutine: the control streams a peer opened ([CriticalStreamGuard]), the
 * streams given up ([StreamsGivenUp]) and the sections that wait for the peer's insertions ([InsertsOwed]). In every order one more than allowed
 * is found, no fewer, and nothing waits once nothing does.
 *
 * [CountsInTwoStepsModel] is the control: counts that are read and written a step apart. It must fail.
 */
internal abstract class PeerRulesModel {
    private val refusedClaims = AtomicInteger()
    private val endings = AtomicInteger()

    /** Whether a control stream is the peer's first. */
    protected abstract fun claim(): Boolean

    /** Whether the connection goes on after one more stream was given up; one may be. */
    protected abstract fun giveUp(): Boolean

    protected abstract fun waits()

    protected abstract fun waitsNoMore()

    protected abstract fun isOwed(): Boolean

    @Operation
    fun aControlStream() {
        if (!claim()) refusedClaims.incrementAndGet()
    }

    @Operation
    fun aStreamIsGivenUp() {
        if (!giveUp()) endings.incrementAndGet()
    }

    @Operation
    fun aSectionWaitsAndGoesOn() {
        waits()
        waitsNoMore()
    }

    @Validate
    fun theSecondOfTwoIsFound() {
        check(refusedClaims.get() == 1) { "two control streams, ${refusedClaims.get()} refused" }
        check(endings.get() == 1) { "two streams given up where one may be, ${endings.get()} were too many" }
        check(!isOwed()) { "no section waits, and an insertion is owed" }
    }
}

internal class RealPeerRulesModel : PeerRulesModel() {
    private object StillClock : Clock {
        override fun now(): Nanos = Nanos(0)

        override suspend fun sleepUntil(time: Nanos) = Unit
    }

    private val guard = CriticalStreamGuard()
    private val givenUp = StreamsGivenUp(StillClock).also { many -> repeat(StreamsGivenUp.AT_ONCE - 1) { many.count().let { } } }
    private val inserts = InsertsOwed { 5.nanoseconds }

    override fun claim(): Boolean = guard.claim(CriticalStreamType.CONTROL) == null

    override fun giveUp(): Boolean = givenUp.count() == AfterGivingUp.ConnectionGoesOn

    override fun waits() = inserts.one()

    override fun waitsNoMore() = inserts.oneLess()

    override fun isOwed(): Boolean = inserts.isOwed() || inserts.heldBackByUs() < Duration.ZERO
}

internal class CountsInTwoStepsModel : PeerRulesModel() {
    private val claimed = AtomicInteger()
    private val many = AtomicInteger()

    override fun claim(): Boolean {
        val first = claimed.get() == 0
        claimed.set(1)
        return first
    }

    override fun giveUp(): Boolean = many.getAndIncrement() == 0

    override fun waits() = Unit

    override fun waitsNoMore() = Unit

    override fun isOwed(): Boolean = false
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(3_000)
        .addCustomScenario {
            parallel {
                repeat(2) {
                    thread {
                        actor(PeerRulesModel::aControlStream)
                        actor(PeerRulesModel::aStreamIsGivenUp)
                        actor(PeerRulesModel::aSectionWaitsAndGoesOn)
                    }
                }
            }
        }

class PeerRulesLincheckTest {
    @Test
    fun oneMoreThanAllowedIsFoundWhicheverStreamSeesIt() = options().check(RealPeerRulesModel::class.java)
}

class CountsInTwoStepsLincheckTest {
    @Test
    fun aClaimReadAndWrittenApartIsCaught() {
        val found = assertFailsWith<LincheckAssertionError> { options().check(CountsInTwoStepsModel::class.java) }
        assertContains(found.stackTraceToString(), "two control streams, 0 refused")
    }
}
