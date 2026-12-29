@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Session
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.transport.DialRoute
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.minutes

/** A session over [TcpConnection.transport] whose connect never answers: a close, or its owner's cancellation, ends both at once. */
class CloseDuringDialTests {
    /** Sockets whose connect is never answered. */
    private class NeverAnswers(
        private val inner: SocketNetwork,
    ) : SocketNetwork by inner {
        val dialling = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()

        override fun allocateClient(
            config: TcpConfig,
            route: DialRoute,
        ): TcpClientConnection {
            val socket = inner.allocateClient(config, route)
            return object : TcpClientConnection by socket {
                override suspend fun open(to: Dial) {
                    dialling.complete(Unit)
                    awaitCancellation()
                }

                override suspend fun close() {
                    closed.complete(Unit)
                    socket.close()
                }
            }
        }
    }

    private object NoMachine : MachineFactory {
        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine = throw AssertionError("no link came up")

        override fun verdict(end: Failure): Failure = end
    }

    private fun NeverAnswers.transport() =
        TcpConnection.transport(
            Dial("peer.test", 7000),
            TransportConfig.Default,
            ClientTls.Plaintext,
            TcpOptions.Default,
            Reach.Through(this),
        )

    @Test
    fun aCloseGivesTheConnectUpAndClosesItsSocket() =
        runTest {
            val network = NeverAnswers(FakeNetwork(this))
            val session = Session(NoMachine, Limits.Default, Reconnect.Default)
            val run = async { session.runOn(network.transport()) }
            network.dialling.await()
            session.close(10.minutes, EndCode.None)
            assertSame<Failure>(End.WeFinished, run.await().last)
            assertEquals(Unit, network.closed.await())
            assertEquals(0L, testScheduler.currentTime, "nothing waited for a time")
        }

    @Test
    fun theOwnersCancellationGivesTheConnectUpToo() =
        runTest {
            val network = NeverAnswers(FakeNetwork(this))
            val session = Session(NoMachine, Limits.Default, Reconnect.Default)
            val run = async { session.runOn(network.transport()) }
            network.dialling.await()
            run.cancelAndJoin()
            network.closed.await()
            assertEquals(0L, testScheduler.currentTime, "nothing waited for a time")
        }
}
