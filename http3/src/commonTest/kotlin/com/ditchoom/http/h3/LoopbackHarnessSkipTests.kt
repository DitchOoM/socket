package com.ditchoom.http.h3

import com.ditchoom.quic.QuicTlsConfig
import kotlin.test.Test
import kotlin.test.fail

/** A platform's reason to skip holds for every loopback test, also for one that does not ask for it. */
class LoopbackHarnessSkipTests {
    private class NoEngineHere : Http3LoopbackHarness() {
        override fun testTlsConfig(): QuicTlsConfig = fail("a skipped test has no server")

        /** What a platform with no QUIC engine does: the body does not run. */
        override suspend fun wrapTestBody(block: suspend () -> Unit) = Unit
    }

    @Test
    fun aBodyDoesNotRunWhereThePlatformSkips() = NoEngineHere().runHttp3LoopbackTest { fail("the body ran where the platform skips") }
}
