package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A failed assertion inside a pair test fails the test with that assertion. A handler the test launched, once cancelled, waits
 * on the pair's virtual clock for its reset to go out, and nothing advanced that clock after the body threw: the run hung.
 * The thread is the hang guard only: the failure is not timing dependent.
 */
class VirtualPairFailureTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    @Test
    fun aFailedAssertionInsideAPairTestSurfacesAsThatFailure() {
        val outcome = AtomicReference<Throwable?>(null)
        val runner =
            Thread {
                try {
                    VirtualPair.with(options) { pair ->
                        val waiting = CompletableDeferred<Unit>()
                        launch {
                            try {
                                waiting.complete(Unit)
                                awaitCancellation()
                            } finally {
                                // The cancelled handler's goodbye: it waits for a second of the pair's virtual time.
                                withContext(NonCancellable) { pair.feedTimer.until(Nanos(pair.clock.at.value + 1_000_000_000L)) }
                            }
                        }
                        waiting.await()
                        throw AssertionError("the assertion of the test")
                    }
                } catch (t: Throwable) {
                    outcome.set(t)
                }
            }
        runner.isDaemon = true
        runner.start()
        runner.join(HANG_GUARD_MILLIS)
        assertFalse(runner.isAlive, "the failed test hung: a cancelled handler waits for a clock nothing advances")
        // The flight recorder adds its report to the message; the assertion leads it.
        val message = assertIs<AssertionError>(outcome.get()).message.orEmpty()
        assertTrue("the assertion of the test" in message, "the failure was not the test's assertion: $message")
    }

    private companion object {
        const val HANG_GUARD_MILLIS = 60_000L
    }
}
