@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpKind
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.writeText
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observer
import com.ditchoom.transport.AttemptResult
import com.ditchoom.transport.ConnectFailed
import com.ditchoom.transport.ConnectPhase
import com.ditchoom.transport.DialAnswer
import com.ditchoom.transport.DialCandidate
import com.ditchoom.transport.DialCheck
import com.ditchoom.transport.DialRefusal
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NameResolution
import com.ditchoom.transport.Resolution
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.Unreachable
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * [DialCheck] on this platform's own TCP engine over loopback. What proves that a refused address was not dialled is a listener there:
 * a dial would have connected.
 */
class DialCheckTcpTests {
    private val loopback = IpAddress("127.0.0.1")

    /** An address of the documentation range (RFC 5737): never dialled here, because the check refuses it. */
    private val refused = IpAddress("192.0.2.1")

    private fun tcpAvailable() = networkCapabilities().transports.contains(TransportKind.TCP)

    /** Refuses every address but [allowed] and keeps what it was asked. */
    private class Only(
        private val allowed: IpAddress,
    ) : DialCheck {
        val asked = MutableStateFlow(emptyList<SocketAddress>())

        override fun check(dial: DialCandidate): DialAnswer {
            asked.update { it + dial.address }
            return if (dial.address.ip == allowed) DialAnswer.Allow else DialAnswer.Refuse(DialRefusal.Stated("only $allowed"))
        }
    }

    private fun checking(check: DialCheck) = TransportConfig.Default.leaked().withDialCheck(check)

    private fun notAllowed(failure: Failure): TransportFailure.Connect.NotAllowed =
        assertIs<TransportFailure.Connect.NotAllowed>(assertIs<Unreachable>(failure).why)

    /** Runs [block] with the port of a listener on loopback that answers every line with itself. */
    private fun withEcho(block: suspend (port: Port) -> Unit) =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val server = PlatformTcpListener.allocate()
            val accepted = server.bind(BindTo.at(loopback, LocalPort.Ephemeral))
            val serving =
                launch(Dispatchers.Default) {
                    accepted.serveEach { client -> client.readString().let { text -> client.write { writeText(text) } }.orThrow() }
                }
            try {
                block(server.port())
            } finally {
                server.close()
                serving.cancel()
            }
        }

    private suspend fun echoes(
        host: String,
        port: Port,
        config: TransportConfig,
    ) = connectTcp(Dial(host, port), config) {
        write { writeText("hello") }.orThrow()
        assertEquals("hello", readString())
    }.orReturn { error("no connection to $host: $it") }

    @Test
    fun aLiteralIsAskedAboutAndRefused() =
        withEcho { port ->
            val failure = notAllowed(dialFailure("127.0.0.1", port.number, checking(DialCheck.PublicAddressesOnly)))
            assertEquals(DialRefusal.NotPublic(IpKind.Loopback), failure.why)
            assertEquals(SocketAddress(loopback, port), failure.dialed.address)
        }

    @Test
    fun anAllowedLiteralIsAskedAboutOnceAndConnects() =
        withEcho { port ->
            val only = Only(loopback)
            echoes("127.0.0.1", port, checking(only))
            assertEquals(listOf(SocketAddress(loopback, port)), only.asked.value)
        }

    /** With no resolver of the caller's: Apple resolves the name itself here because a check is set. */
    @Test
    fun aNameIsAskedAboutByItsAddressOnThePlatformsOwnResolution() =
        withEcho { port ->
            echoes("localhost", port, checking(Only(loopback)))
            val failure = notAllowed(dialFailure("localhost", port.number, checking(DialCheck.PublicAddressesOnly)))
            assertEquals(DialRefusal.NotPublic(IpKind.Loopback), failure.why)
        }

    @Test
    fun aNameWhoseFirstAddressIsRefusedConnectsToTheNext() =
        withEcho { port ->
            val only = Only(loopback)
            val config = checking(only).withNameResolution(NameResolution.Via { Resolution.Resolved(listOf(refused, loopback)) })
            echoes("echo.example", port, config)
            assertEquals(listOf(SocketAddress(refused, port), SocketAddress(loopback, port)), only.asked.value)
        }

    @Test
    fun aNameWithNoAddressAllowedFailsAndTheObserverSeesEachRefusal() =
        withEcho { port ->
            val told = CompletableDeferred<ConnectFailed>()
            val config =
                checking(DialCheck.PublicAddressesOnly)
                    .withNameResolution(NameResolution.Via { Resolution.Resolved(listOf(refused, loopback)) })
                    .observe(Tcp.Info, Observer { if (it is ConnectFailed) told.complete(it) })
            val failure = notAllowed(dialFailure("echo.example", port.number, config))
            assertEquals(SocketAddress(loopback, port), failure.dialed.address, "the last one")
            val attempts =
                told
                    .await()
                    .timing.phases
                    .filterIsInstance<ConnectPhase.Attempt>()
            assertEquals(listOf(refused, loopback), attempts.map { it.address })
            assertEquals(
                listOf(IpKind.Documentation, IpKind.Loopback).map { DialRefusal.NotPublic(it) },
                attempts.map { notAllowed(assertIs<AttemptResult.Lost>(it.result).failure).why },
            )
        }

    @Test
    fun aRefusedAddressNeverHidesWhatDiallingAnAllowedOneCameTo() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val config =
                checking(Only(loopback))
                    .withNameResolution(NameResolution.Via { Resolution.Resolved(listOf(loopback, refused)) })
            assertIs<TransportFailure.Connect.Refused>(assertIs<Unreachable>(dialFailure("refused.example", 1, config)).why)
        }

    @Test
    fun aNameThatResolvesDifferentlyForTheNextDialIsJudgedByTheNewAddress() =
        withEcho { port ->
            val answers = ArrayDeque(listOf(loopback, refused))
            val only = Only(loopback)
            val config = checking(only).withNameResolution(NameResolution.Via { Resolution.Resolved(listOf(answers.removeFirst())) })
            echoes("rebinding.example", port, config)
            assertEquals(refused, notAllowed(dialFailure("rebinding.example", port.number, config)).dialed.address.ip)
        }

    @Test
    fun aCheckThatThrowsRefuses() =
        withEcho { port ->
            val failure = notAllowed(dialFailure("127.0.0.1", port.number, checking { throw IllegalStateException("broken list") }))
            assertEquals("broken list", assertIs<DialRefusal.CheckThrew>(failure.why).thrown.message)
        }
}
