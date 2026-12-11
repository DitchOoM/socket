package com.ditchoom.quic.quiche

import com.ditchoom.quic.HandshakePolicy
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The interop client bounds each connection's handshake well inside the runner's limit. Against kwik under
 * `handshakeloss` (30% loss), kwik acknowledged every PTO probe and never re-sent its lost ServerHello, so its
 * ACK-only Initials kept the idle timer alive and one handshake ran 265 s, until the runner killed the test at 300 s.
 */
class InteropClientHandshakeBoundTests {
    @Test
    fun clientHandshakeIsBoundedInsideTheRunnersMulticonnectBudget() {
        val policy = assertIs<HandshakePolicy.Bounded>(interopClientOptions().handshakePolicy)
        // handshakeloss/handshakecorruption: 50 connections in a 300 s test (quic-interop-runner TestCaseHandshakeLoss).
        assertTrue(policy.bound <= 60.seconds, "a stuck handshake must end in at most 60 s, not ${policy.bound}")
        assertTrue(policy.bound < CONNECT_TIMEOUT, "the handshake bound, not the connect timeout, ends a stuck handshake")
    }

    @Test
    fun serverKeepsItsHandshakeUntilClosed() {
        assertIs<HandshakePolicy.UntilClosed>(interopBaseOptions().handshakePolicy)
    }
}
