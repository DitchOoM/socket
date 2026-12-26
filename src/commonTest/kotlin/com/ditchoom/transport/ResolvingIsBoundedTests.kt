@file:OptIn(InternalSocketApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.transport

import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

/** A resolver that never answers ends with the connect timeout, on the test's virtual clock. */
class ResolvingIsBoundedTests {
    private val config = TransportConfig.Default.withConnectTimeout(5.seconds)

    @Test
    fun aResolverThatNeverAnswersIsTimedOut() =
        runTest {
            val silent = config.withNameResolution(NameResolution.Via { awaitCancellation() })
            val failure = assertFailsWith<TransportException> { silent.endpointsOf(Dial("example.test", 443)) }.failure
            assertEquals(TransportFailure.UnknownHost.ResolveFailed(Host("example.test") as Host.Name, ResolveFailure.TimedOut), failure)
            assertEquals(5_000, currentTime)
        }

    @Test
    fun anAddressIsNotAskedFor() =
        runTest {
            val silent = config.withNameResolution(NameResolution.Via { awaitCancellation() })
            assertEquals(
                listOf(SocketAddress(IpAddress("192.0.2.1"), Port(443))),
                silent.endpointsOf(Dial("192.0.2.1", 443)),
            )
            assertEquals(0, currentTime)
        }
}
