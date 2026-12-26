@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.writeText
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.HostResolver
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NameResolution
import com.ditchoom.transport.Resolution
import com.ditchoom.transport.ResolveFailure
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.Unreachable
import com.ditchoom.transport.happyEyeballsOrder
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readString
import com.ditchoom.transport.resolvedInOrder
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
    private val v6a = IpAddress("2001:db8::1")
    private val v6b = IpAddress("2001:db8::2")
    private val v4a = IpAddress("192.0.2.1")
    private val v4b = IpAddress("192.0.2.2")

    /** RFC 5737 TEST-NET-1: never routed, so a SYN there is dropped or refused, never answered. */
    private val unreachable = IpAddress("192.0.2.1")
    private val loopback = IpAddress("127.0.0.1")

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
        assertEquals(Resolution.NoAddress(name("example.invalid")), resolvedInOrder(emptyList(), name("example.invalid")))
    }

    @Test
    fun localhostIsLoopbackWithoutAQueryIPv4First() =
        runTestNoTimeSkipping {
            val loopback = listOf(IpAddress("127.0.0.1"), IpAddress("::1"))
            for (name in listOf("localhost", "LocalHost.", "api.localhost")) {
                assertEquals(loopback, assertIs<Resolution.Resolved>(HostResolver.platform().resolve(name(name)), name).candidates, name)
            }
        }

    @Test
    fun aNameThatDoesNotExistIsAnAnswerNotAnException() =
        runTestNoTimeSkipping {
            val answer = HostResolver.platform().resolve(name("this.host.does.not.exist.invalid"))
            assertTrue(answer is Resolution.Failed || answer is Resolution.NoAddress, "got $answer")
            if (answer is Resolution.Failed) {
                val expected =
                    if (tcpAvailable()) {
                        listOf(ResolveFailure.Unexplained, ResolveFailure.TimedOut, ResolveFailure.NoNetwork)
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
            val server = PlatformTcpListener.allocate()
            val accepted = server.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val serverJob =
                launch(Dispatchers.Default) {
                    accepted.serveEach { client ->
                        client.readString().let { text -> client.write { writeText(text) } }.orThrow()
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
                connectTcp(Dial("echo.example", server.port()), config) {
                    write { writeText("fallback") }.orThrow()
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
            // The two loopback addresses every machine may have, with nothing listening on the port, so no outside network decides the
            // outcome. The last attempt is IPv4's, which is refused at once; a host without IPv6 only fails the first one another way.
            // (127.0.0.2 is not usable here: macOS configures 127.0.0.1 alone, and a dial to another 127/8 address goes unanswered.)
            val config =
                TransportConfig.Default
                    .leaked()
                    .withNameResolution(NameResolution.Via { Resolution.Resolved(listOf(IpAddress("::1"), loopback)) })
            assertIs<TransportFailure.Connect.Refused>(assertIs<Unreachable>(dialFailure("refused.example", REFUSED_PORT, config)).why)
        }

    @Test
    fun aResolverThatAnswersNoAddressIsAnUnknownHost() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val config = TransportConfig.Default.leaked().withNameResolution(NameResolution.Via { Resolution.NoAddress(it) })
            assertIs<TransportFailure.UnknownHost>(assertIs<Unreachable>(dialFailure("nowhere.example", 9, config)).why)
        }
}

private fun name(text: String): Host.Name = Host(text) as Host.Name
