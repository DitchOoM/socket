@file:OptIn(InternalSocketApi::class, InternalIoApi::class, ExperimentalDatagramApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.ScopeEnded
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * `bindUdp`, `openUdp` and the datagram link on real sockets, on every platform: what an owner ends, and what the three forms
 * answer. No timing: each assertion follows a result.
 */
class UdpOwnerTests {
    private val config = TransportConfig.Default.withBufferFactory(BufferFactory.deterministic()).leaked()

    private fun <T> okOf(outcome: Outcome<T, Failure>): T? = outcome.fold({ it }, { null })

    private fun failureOf(outcome: Outcome<*, *>): Failure = outcome.fold({ error("expected a failure, got $it") }, { it })

    @Test
    fun aBoundChannelEndsWithItsOwner() =
        runTest {
            val owner = ConnectionScope(CoroutineScope(Job()), config)
            val channel = assertNotNull(okOf(owner.bindUdp(BindTo.loopback(LocalPort.Ephemeral))))
            assertTrue(channel.isOpen)
            assertSame(ShutdownReport.Clean.Confirmed, owner.shutdown())
            assertFalse(channel.isOpen, "the owner's end closed the channel")
        }

    @Test
    fun aChannelClosedOnItsOwnLeavesTheOwnerAndAnotherOneEndsWithIt() =
        runTest {
            val owner = ConnectionScope(CoroutineScope(Job()), config)
            val server = assertNotNull(okOf(owner.bindUdp(BindTo.loopback(LocalPort.Ephemeral))))
            val client =
                assertNotNull(
                    okOf(owner.openUdp(Dial("127.0.0.1", server.localAddress.port.number), from = BindTo.loopback(LocalPort.Ephemeral))),
                )
            assertSame(ShutdownReport.Clean.Confirmed, client.close(Shutdown.Graceful()))
            assertFalse(client.isOpen)
            assertSame(ShutdownReport.Clean.Confirmed, client.close(Shutdown.Immediate), "a second end says nothing more")
            assertTrue(server.isOpen, "closing one channel leaves the owner's others")
            assertSame(ShutdownReport.Clean.Confirmed, owner.shutdown(Shutdown.Immediate))
            assertFalse(server.isOpen)
        }

    @Test
    fun aChannelThatSentADatagramIsHandedOverAndNeverConfirmed() =
        runTest {
            val owner = ConnectionScope(CoroutineScope(Job()), config)
            val server = assertNotNull(okOf(owner.bindUdp(BindTo.loopback(LocalPort.Ephemeral))))
            val sent =
                assertNotNull(
                    okOf(owner.openUdp(Dial("127.0.0.1", server.localAddress.port.number), from = BindTo.loopback(LocalPort.Ephemeral))),
                )
            val silent =
                assertNotNull(
                    okOf(owner.openUdp(Dial("127.0.0.1", server.localAddress.port.number), from = BindTo.loopback(LocalPort.Ephemeral))),
                )
            val payload = BufferFactory.Default.allocate(1.bytes)
            payload.writeByte(1)
            payload.resetForRead()
            assertSame(DatagramSend.Sent, sent.send(payload))
            assertSame(
                ShutdownReport.Clean.Confirmed,
                silent.close(Shutdown.Graceful()),
                "it sent nothing: there is nothing to have arrived",
            )
            assertEquals(
                1,
                assertIs<ShutdownReport.Clean.HandedOver>(sent.close(Shutdown.Graceful()), "UDP has no acknowledgement").connections,
            )
            assertSame(ShutdownReport.Clean.Confirmed, owner.shutdown(), "the bound channel left sent nothing")
        }

    @Test
    fun channelCloseOnTheChannelItselfLeavesTheOwnerToo() =
        runTest {
            val owner = ConnectionScope(CoroutineScope(Job()), config)
            val channel = assertNotNull(okOf(owner.bindUdp(BindTo.loopback(LocalPort.Ephemeral))))
            channel.close()
            assertFalse(channel.isOpen)
            assertSame(ShutdownReport.Clean.Confirmed, owner.shutdown())
        }

    @Test
    fun anOpenOnAnOwnerThatEndedAnswersScopeEndedAndOpensNothing() =
        runTest {
            val owner = ConnectionScope(CoroutineScope(Job()), config)
            assertSame(ShutdownReport.Clean.Confirmed, owner.shutdown())
            assertIs<ScopeEnded>(failureOf(owner.bindUdp(BindTo.loopback(LocalPort.Ephemeral))))
            assertIs<ScopeEnded>(failureOf(owner.openUdp(Dial("127.0.0.1", 9), from = BindTo.loopback(LocalPort.Ephemeral))))
        }

    @Test
    fun theOwnerlessBlockFormEndsTheChannelWithTheBlock() =
        runTest {
            var seen: AnyPeerDatagramChannel? = null
            val result =
                bindUdp(BindTo.loopback(LocalPort.Ephemeral), config = config) {
                    seen = this
                    localAddress.port.number
                }
            assertTrue(assertNotNull(okOf(result)) > 0)
            assertFalse(assertNotNull(seen).isOpen, "the block's return closed the channel")
        }

    @Test
    fun aThrowOutOfTheBlockClosesOnlyThatChannelAndGoesOnToTheCaller() =
        runTest {
            val owner = ConnectionScope(CoroutineScope(Job()), config)
            val other = assertNotNull(okOf(owner.bindUdp(BindTo.loopback(LocalPort.Ephemeral))))
            var seen: AnyPeerDatagramChannel? = null
            assertFailsWith<IllegalStateException> {
                owner.bindUdp(BindTo.loopback(LocalPort.Ephemeral)) {
                    seen = this
                    error("boom")
                }
            }
            assertFalse(assertNotNull(seen).isOpen)
            assertTrue(other.isOpen, "a throw ends only the channel whose block threw")
            assertSame(ShutdownReport.Clean.Confirmed, owner.shutdown())
        }

    @Test
    fun aLinkOpensWhereThePlatformHasAnEngineAndEndsWithItsOwner() =
        runTest {
            val owner = ConnectionScope(CoroutineScope(Job()), config)
            val opened = owner.openDatagramLink(BindTo.loopback(LocalPort.Ephemeral))
            val link = okOf(opened)
            if (link == null) {
                // The browser has no datagram engine: the open says so, and nothing is held.
                assertIs<NoDatagramEngine>(failureOf(opened))
            } else {
                assertTrue(link.local.port > 0, "the system chose a port")
                assertSame(ShutdownReport.Clean.Confirmed, owner.shutdown())
                assertTrue(link.owned.isEnded)
            }
        }
}
