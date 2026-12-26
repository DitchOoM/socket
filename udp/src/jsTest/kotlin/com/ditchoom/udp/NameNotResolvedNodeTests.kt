package com.ditchoom.udp

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.ResolveFailure
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** A name the resolver does not know is the failure a TCP connect answers for it, not an exception only this platform has. */
@OptIn(ExperimentalDatagramApi::class)
class NameNotResolvedNodeTests {
    @Test
    fun aNameThatDoesNotResolveIsTheTypedFailure() =
        runTest {
            // RFC 6761 section 6.4: no resolver has an address for it, with a network or without one.
            val raised = assertFailsWith<TransportException> { UdpSocket.resolve(Host("nosuch.invalid"), Port(443)) }
            assertEquals(Host("nosuch.invalid"), assertIs<TransportFailure.UnknownHost.ResolveFailed>(raised.failure).name)
        }

    @Test
    fun theResolversCodeIsNamed() {
        assertEquals<ResolveFailure>(ResolveFailure.NotFound, lookupFailureOf("ENOTFOUND"))
        assertEquals<ResolveFailure>(ResolveFailure.TimedOut, lookupFailureOf("EAI_AGAIN"))
        assertEquals<ResolveFailure>(ResolveFailure.NoNetwork, lookupFailureOf("ENETUNREACH"))
        assertEquals<ResolveFailure>(ResolveFailure.Os(-1), lookupFailureOf(null))
    }
}
