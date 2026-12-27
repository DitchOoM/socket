package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.NameResolution
import com.ditchoom.transport.Resolution
import com.ditchoom.transport.ResolveFailure
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** A connect whose resolver never answers ends at its connect timeout, on every platform; the hour is virtual and only names the hang. */
class SilentResolverTests {
    @Test
    fun aConnectEndsAlthoughItsResolverNeverAnswers() =
        runTest {
            if (!networkCapabilities().transports.contains(TransportKind.TCP)) return@runTest
            val silent = NameResolution.Via { awaitCancellation() }
            val config =
                TransportConfig.Default
                    .leaked()
                    .withConnectTimeout(5.seconds)
                    .withNameResolution(silent)
            // A process's first open waits for a thread of its own; made here, outside the virtual clock, which would run past the hour meanwhile.
            withContext(Dispatchers.Default) {
                assertFailsWith<TransportException> {
                    TcpConnection
                        .allocate(
                            config.withNameResolution(NameResolution.Via { Resolution.NoAddress(it) }),
                        ).open(Dial("example.test", 443))
                }
            }
            val ended =
                assertFailsWith<TransportException> {
                    withTimeoutOrNull(1.hours) { TcpConnection.allocate(config).open(Dial("example.test", 443)) }
                }
            assertEquals(ResolveFailure.TimedOut, assertIs<TransportFailure.UnknownHost.ResolveFailed>(ended.failure).why)
        }
}
