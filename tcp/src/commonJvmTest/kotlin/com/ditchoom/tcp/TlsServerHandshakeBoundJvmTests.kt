package com.ditchoom.tcp

import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

/** The shared proof ([aHandshakeUnderWayEndsAtTheBudgetAndTheNextClientIsServed]) on this platform's server. */
class TlsServerHandshakeBoundJvmTests {
    @Test
    fun aHandshakeUnderWayEndsAtTheBudgetAndTheNextClientIsServed() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            aHandshakeUnderWayEndsAtTheBudgetAndTheNextClientIsServed(TlsServerHandshakeBoundJvmTests::class)
        }
}
