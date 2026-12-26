package com.ditchoom.udp

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.ResolveFailure
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.runBlocking
import platform.posix.EAI_AGAIN
import platform.posix.EAI_FAIL
import platform.posix.EAI_NONAME
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** A name the resolver does not know is the failure a TCP connect answers for it, not an exception only this platform has. */
@OptIn(ExperimentalDatagramApi::class)
class NameNotResolvedNativeTests {
    @Test
    fun aNameThatDoesNotResolveIsTheTypedFailure() =
        runBlocking<Unit> {
            // RFC 6761 section 6.4: no resolver has an address for it, with a network or without one.
            val raised = assertFailsWith<TransportException> { UdpSocket.resolve(Host("nosuch.invalid"), Port(443)) }
            assertEquals(Host("nosuch.invalid"), assertIs<TransportFailure.UnknownHost.ResolveFailed>(raised.failure).name)
        }

    @Test
    fun theResolversCodeIsNamed() {
        assertEquals<ResolveFailure>(ResolveFailure.NotFound, lookupFailureOf(EAI_NONAME))
        assertEquals<ResolveFailure>(ResolveFailure.TimedOut, lookupFailureOf(EAI_AGAIN))
        assertEquals<ResolveFailure>(ResolveFailure.Os(EAI_FAIL), lookupFailureOf(EAI_FAIL))
    }
}
