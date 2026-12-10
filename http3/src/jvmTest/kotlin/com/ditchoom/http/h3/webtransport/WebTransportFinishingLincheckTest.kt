package com.ditchoom.http.h3.webtransport

import com.ditchoom.quic.QuicStreamId
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import kotlin.test.Test

/**
 * Sessions end on any thread while a CONNECT waits for the ended ones to put their end on the wire. The claims, model
 * checked: a waiter is always woken (no lost wake-up, which Lincheck reports as a hang), and the count of finishing
 * sessions is never negative, whoever settles and finishes first.
 */
class WebTransportFinishingLincheckTest {
    private val table = testSessions(limit = WebTransportSessionLimit(2u))
    private val first = (table.admit(QuicStreamId(0)) as SessionAdmit.Admitted).session.also { it.opened() }
    private val second = (table.admit(QuicStreamId(4)) as SessionAdmit.Admitted).session.also { it.opened() }

    private fun WebTransportSessionCore.endAndFinish() {
        settle(WebTransportSessionEnd.ByLocal(WebTransportClose.Clean))
        wireFinished()
    }

    @Operation
    fun endFirst() = first.endAndFinish()

    @Operation
    fun endSecond() = second.endAndFinish()

    @Operation
    suspend fun waiter(): String {
        table.awaitNoneFinishing()
        return "none finishing"
    }

    @Validate
    fun neverNegative() = check(table.finishingCount >= 0) { "finishing count is ${table.finishingCount}" }

    @Test
    fun aWaiterIsWokenWhateverTheOrderOfEndsAndFinishes() {
        ModelCheckingOptions()
            .addCustomScenario {
                parallel {
                    thread { actor(WebTransportFinishingLincheckTest::waiter) }
                    thread { actor(WebTransportFinishingLincheckTest::endFirst) }
                    thread { actor(WebTransportFinishingLincheckTest::endSecond) }
                }
            }.threads(3)
            .actorsPerThread(1)
            .iterations(50)
            .invocationsPerIteration(500)
            .check(this::class)
    }
}
