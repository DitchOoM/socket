package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.observe.LoopEnd
import kotlin.test.Test
import kotlin.test.assertSame

/** A connection whose loop thread threw reports what it threw, as the cause of the exception its callers get. */
class LoopFailedCauseTests {
    private class Boom : Throwable()

    @Test
    fun theThrowableOfAFailedLoopIsTheCauseOfTheCloseExceptionCallersGet() {
        val boom = Boom()
        val raised = QuicCloseException(publicEndOf(ConnEnd.LoopFailed(LoopEnd.PassFailed(boom))), QuicCloseCircumstance.LoopThreadFailed)
        assertSame(boom, raised.cause)
    }
}
