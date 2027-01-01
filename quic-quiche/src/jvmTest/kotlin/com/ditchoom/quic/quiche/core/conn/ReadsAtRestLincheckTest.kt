package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.IdleMemory
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.quiche.LincheckBudget
import com.ditchoom.quic.quiche.core.sched.loopPort
import com.ditchoom.quic.quiche.core.testing.FakePoller
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test

/**
 * A loop's list of the connections that keep a read buffer ([ReadsAtRest]), model checked as it is used: readers on any thread keep a
 * buffer of one of two connections while the loop's tick comes. The audit after each run: a tick is armed for as long as a buffer is
 * kept, and once nobody reads any more every buffer and place is given back and nothing is armed.
 */
class ReadsAtRestLincheckTest {
    private val now = AtomicLong()
    private val port = loopPort(FakePoller(), { Nanos(0L) })
    private val rests = ReadsAtRest()
    private val list = RestList.OfLoop(rests, port) { Nanos(now.get()) }
    private val first = Reads(list)
    private val second = Reads(list)

    private class Reads(
        list: RestList,
    ) {
        val kept = AtomicInteger()
        private val seat = RestSeat { kept.set(0) }.also { it.on(list) }

        fun read() {
            kept.set(1)
            seat.read()
        }
    }

    @Operation
    fun readFirst() = first.read()

    @Operation
    fun readSecond() = second.read()

    /** The loop's thread only. */
    @Operation
    fun tick() = port.fireDue(Nanos(now.addAndGet(IdleMemory.KEPT_NANOS)))

    @Validate
    fun everyBufferGoesBackAndTheTickEnds() {
        repeat(MOST_TICKS) {
            port.fireDue(Nanos(now.get()))
            val armed = port.nextDue(Nanos(now.get())).fold({ false }, { true })
            check(armed || first.kept.get() + second.kept.get() == 0) { "a buffer is kept and no tick is armed" }
            if (!armed) {
                repeat(ReadsAtRest.MOST_KEPT) { check(rests.enter() == RestRoom.Free) { "a place is still taken" } }
                check(rests.enter() == RestRoom.Full) { "a place was given back twice" }
                return
            }
            tick()
        }
        error("the tick goes on with nobody reading")
    }

    @Test
    fun noBufferIsForgottenAndNoTickIsLeft() {
        ModelCheckingOptions()
            .sequentialSpecification(ReadsAtRestSpec::class.java)
            .addCustomScenario {
                initial { actor(ReadsAtRestLincheckTest::readFirst) }
                parallel {
                    thread { actor(ReadsAtRestLincheckTest::readFirst) }
                    thread {
                        actor(ReadsAtRestLincheckTest::tick)
                        actor(ReadsAtRestLincheckTest::tick)
                    }
                }
            }.addCustomScenario {
                parallel {
                    thread { actor(ReadsAtRestLincheckTest::readFirst) }
                    thread { actor(ReadsAtRestLincheckTest::readSecond) }
                    thread {
                        actor(ReadsAtRestLincheckTest::tick)
                        actor(ReadsAtRestLincheckTest::tick)
                    }
                }
            }.iterations(0)
            .invocationsPerIteration(LincheckBudget.scaled(5_000))
            .check(this::class)
    }

    private companion object {
        const val MOST_TICKS = 5
    }
}

/** What every operation promises to a caller: nothing observable but that the audit holds. */
class ReadsAtRestSpec {
    fun readFirst() = Unit

    fun readSecond() = Unit

    fun tick() = Unit
}
