@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.ClientSocket
import com.ditchoom.transport.ConnectionFailureReason
import com.ditchoom.transport.HostResolver
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.IpFamily
import com.ditchoom.transport.NameResolution
import com.ditchoom.transport.Resolution
import com.ditchoom.transport.ResolveFailure
import com.ditchoom.transport.ResolvedAddress
import com.ditchoom.transport.ServerSocket
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.Unreachable
import com.ditchoom.transport.happyEyeballsOrder
import com.ditchoom.transport.readString
import com.ditchoom.transport.resolvedInOrder
import com.ditchoom.transport.writeString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A name stands for every address it resolves to, and a connect that stops at the first one is a
 * defect the JVM had: `getByName` returns one record, so a host whose AAAA is unreachable never fell
 * back to its A. These pin the answer's shape, the order, and that every platform tries the next
 * address when the first does not answer.
 */
class HostResolverTests {
    private val v6a = ResolvedAddress("2001:db8::1", IpFamily.V6)
    private val v6b = ResolvedAddress("2001:db8::2", IpFamily.V6)
    private val v4a = ResolvedAddress("192.0.2.1", IpFamily.V4)
    private val v4b = ResolvedAddress("192.0.2.2", IpFamily.V4)

    /** RFC 5737 TEST-NET-1: never routed, so a SYN there is dropped or refused, never answered. */
    private val unreachable = ResolvedAddress("192.0.2.1", IpFamily.V4)
    private val loopback = ResolvedAddress("127.0.0.1", IpFamily.V4)

    private fun tcpAvailable() = networkCapabilities().transports.contains(TransportKind.TCP)

    @Test
    fun familiesAreInterleavedStartingWithTheResolversFirst() {
        assertEquals(listOf(v6a, v4a, v6b, v4b), happyEyeballsOrder(listOf(v6a, v6b, v4a, v4b)))
        assertEquals(listOf(v4a, v6a, v4b, v6b), happyEyeballsOrder(listOf(v4a, v4b, v6a, v6b)))
    }

    @Test
    fun theOrderWithinAFamilyIsTheResolvers() {
        assertEquals(listOf(v6b, v4b, v6a, v4a), happyEyeballsOrder(listOf(v6b, v6a, v4b, v4a)))
        assertEquals(listOf(v4a, v4b), happyEyeballsOrder(listOf(v4a, v4b)))
        assertEquals(listOf(v6a, v4a, v4b), happyEyeballsOrder(listOf(v6a, v4a, v4b)))
    }

    @Test
    fun aResolvedAnswerIsNeverEmpty() {
        assertFailsWith<IllegalArgumentException> { Resolution.Resolved(emptyList()) }
        assertEquals(Resolution.NoAddress("example.invalid"), resolvedInOrder(emptyList(), "example.invalid"))
    }

    @Test
    fun localhostIsLoopbackWithoutAQueryIPv4First() =
        runTestNoTimeSkipping {
            val loopback = listOf(ResolvedAddress("127.0.0.1", IpFamily.V4), ResolvedAddress("::1", IpFamily.V6))
            for (name in listOf("localhost", "LocalHost.", "api.localhost")) {
                assertEquals(loopback, assertIs<Resolution.Resolved>(HostResolver.platform().resolve(name), name).candidates, name)
            }
        }

    @Test
    fun theResolverAnswersAnAddressLiteralWithItselfWithoutAskingDns() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            for ((literal, family) in listOf("127.0.0.1" to IpFamily.V4, "::1" to IpFamily.V6, "192.0.2.7" to IpFamily.V4)) {
                val resolved = assertIs<Resolution.Resolved>(HostResolver.platform().resolve(literal), literal)
                val answer = resolved.candidates.single()
                assertEquals(family, answer.family, literal)
                // The JDK writes ::1 out in full; any spelling of the same address is itself.
                assertTrue(answer.ip == literal || (literal == "::1" && answer.ip == "0:0:0:0:0:0:0:1"), "$literal answered ${answer.ip}")
            }
        }

    @Test
    fun aNameThatDoesNotExistIsAnAnswerNotAnException() =
        runTestNoTimeSkipping {
            val answer = HostResolver.platform().resolve("this.host.does.not.exist.invalid")
            assertTrue(answer is Resolution.Failed || answer is Resolution.NoAddress, "got $answer")
            if (answer is Resolution.Failed) {
                val expected =
                    if (tcpAvailable()) {
                        listOf(ResolveFailure.NotFound, ResolveFailure.TimedOut, ResolveFailure.NoNetwork)
                    } else {
                        listOf(ResolveFailure.Unsupported)
                    }
                assertTrue(answer.why in expected, "a name that does not exist is a typed failure, got ${answer.why}")
            }
        }

    @Test
    fun aConnectFallsBackToTheNextAddressWhenTheFirstDoesNotAnswer() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val server = ServerSocket.allocate()
            val accepted = server.bind(host = "127.0.0.1")
            val serverJob =
                launch(Dispatchers.Default) {
                    accepted.serveEach { client ->
                        client.writeString(client.readString())
                    }
                }
            // The connect's own timeout is far past this test's 60 s guard, and so is the OS's for an address that never answers:
            // a connect that waited out the first address (rather than racing the second after one attempt delay,
            // RFC 8305: 250 ms) would not return, and the guard fails it. Nothing reads how long the connect took.
            val config =
                TransportConfig.Default.leaked().withConnectTimeout(10.minutes).withNameResolution(
                    NameResolution.Via {
                        Resolution.Resolved(listOf(unreachable, loopback))
                    },
                )
            try {
                ClientSocket
                    .connect("echo.example", server.port(), config) {
                        writeString("fallback")
                        assertEquals("fallback", readString())
                    }.orReturn { error("no connection: $it") }
            } finally {
                server.close()
                serverJob.cancel()
            }
        }

    @Test
    fun aConnectWithNoReachableAddressFailsWithTheLastAttemptsError() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val config =
                TransportConfig.Default
                    .leaked()
                    .withConnectTimeout(
                        1.seconds,
                    ).withNameResolution(NameResolution.Via { Resolution.Resolved(listOf(unreachable)) })
            // The JVM's own per-attempt deadline, every other backend's typed one, or an ICMP unreachable from the first hop.
            assertIs<Unreachable>(dialFailure("blackhole.example", 9, config), "192.0.2.1 must not accept a connection")
        }

    @Test
    fun aResolverThatAnswersNoAddressIsAnUnknownHost() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val config = TransportConfig.Default.leaked().withNameResolution(NameResolution.Via { Resolution.NoAddress(it) })
            assertEquals(ConnectionFailureReason.UnknownHost, assertIs<Unreachable>(dialFailure("nowhere.example", 9, config)).why)
        }
}
