package com.ditchoom.testsuite.mainthread

import com.ditchoom.address.Host
import com.ditchoom.transport.HostResolver
import com.ditchoom.transport.Resolution
import com.ditchoom.transport.ResolveFailure
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Resolving a hostname through the public resolver, on the main-like thread, in a fresh JVM (no cache). */
class DnsMainThreadSafetyTest {
    @Test
    fun platformResolverResolvesLocalhost() =
        runOnMainLike {
            HostResolver.platform().resolve(Host("localhost") as Host.Name)
            assertOnMainLike("HostResolver.resolve")
        }

    @Test
    fun anUnknownNameIsATypedFailureAndNeverBlocksTheCaller() =
        runOnMainLike {
            val answer = HostResolver.platform().resolve(Host("main-thread-unknown.lookup.invalid") as Host.Name)
            assertOnMainLike("HostResolver.resolve of an unknown name")
            assertEquals(ResolveFailure.Unexplained, assertIs<Resolution.Failed>(answer).why)
        }

    @Test
    fun cancellingALookupOnTheCallerNeverBlocksIt() =
        runOnMainLike {
            val lookup =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    HostResolver.platform().resolve(Host("main-thread-cancelled.lookup.invalid") as Host.Name)
                }
            lookup.cancelAndJoin()
            assertOnMainLike("cancelling HostResolver.resolve")
        }

    /** The control: the JDK lookup the resolver wraps does block this thread, so the passes above mean something. */
    @Test
    fun theJdkLookupItWrapsBlocksTheMainLikeThread() =
        assertBlocksTheMainLikeThread { InetAddress.getAllByName("main-thread-control.lookup.invalid") }
}
