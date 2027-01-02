@file:OptIn(ExperimentalSansIoApi::class, ExperimentalDatagramApi::class)

package com.ditchoom.transport.datagram

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveRecords
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.datagram.receive
import com.ditchoom.io.testkit.datagram.DatagramLinkRules
import com.ditchoom.io.testkit.datagram.MemoryDatagramRig
import com.ditchoom.io.testkit.datagram.MemoryLinkLife
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class OpenDatagramsTests {
    private val config = TransportConfig.Default

    private fun owner() = ConnectionScope(CoroutineScope(Job()), config)

    private fun <T> Outcome<T, DatagramsNotOpened>.opened(): T = fold({ it }, { error("not opened: $it") })

    private fun bytesOf(size: Int) =
        BufferFactory.Default.allocate(size.bytes).also { b ->
            for (i in 0 until size) b[i] = i.toByte()
        }

    @Test
    fun aReceiveWaitingForADatagramIsWokenByTheLinkAndLentTheBytes() =
        runTest {
            val rig = MemoryDatagramRig()
            val owner = owner()
            val channel = owner.openDatagrams(over = rig.link).opened()
            val got =
                withContext(Dispatchers.Default) {
                    val waiting = async { channel.receive { it.payload.remaining } }
                    delay(50)
                    rig.arrive(17)
                    withTimeout(5000) { waiting.await() }
                }
            assertEquals(17, assertIs<DatagramReceipt.Received<Int>>(got).value)
            assertSame(ShutdownReport.Clean.Confirmed, owner.shutdown())
            assertSame(MemoryLinkLife.Closed, rig.link.life, "the owner's end closed the link")
        }

    @Test
    fun aDatagramThatWaitedBeforeTheOpenIsReceivedAndSendsGoToThePeer() =
        runTest {
            val rig = MemoryDatagramRig()
            rig.arrive(5)
            val owner = owner()
            val channel = owner.openDatagrams(over = rig.link).opened()
            assertEquals(5, assertIs<DatagramReceipt.Received<Int>>(channel.receive { it.payload.remaining }).value)
            assertSame(DatagramSend.Sent, channel.send(bytesOf(9)))
            assertEquals(1, rig.peerTook())
            assertIs<ShutdownReport.Clean.HandedOver>(owner.shutdown())
        }

    @Test
    fun aSendLargerThanTheLinkCarriesIsDroppedAsTooBig() =
        runTest {
            val rig = MemoryDatagramRig()
            val owner = owner()
            val channel = owner.openDatagrams(over = rig.link).opened()
            assertSame(DatagramSend.Dropped.TooBig, channel.send(bytesOf(1201)))
            assertSame(ShutdownReport.Clean.Confirmed, owner.shutdown())
        }

    @Test
    fun theBlockFormEndsTheChannelAndTheLinkWithTheBlock() =
        runTest {
            val rig = MemoryDatagramRig()
            val result = owner().openDatagrams(over = rig.link) { send(bytesOf(3)) }
            assertSame(DatagramSend.Sent, result.fold({ it }, { error(it) }))
            assertSame(MemoryLinkLife.Closed, rig.link.life)
            assertEquals(1, rig.peerTook(), "what was sent before the block ended left")
        }

    @Test
    fun aClosedChannelAnswersItsEndToAReceiveAndDropsASend() =
        runTest {
            val rig = MemoryDatagramRig()
            val owner = owner()
            val channel = owner.openDatagrams(over = rig.link).opened()
            assertSame(ShutdownReport.Clean.Confirmed, channel.close(Shutdown.Graceful()))
            assertIs<DatagramReceipt.Closed>(channel.receive { 1 })
            assertSame(DatagramSend.Dropped.Closed, channel.send(bytesOf(1)))
            assertSame(ShutdownReport.Clean.Confirmed, owner.shutdown())
        }

    @Test
    fun whatTheLinkNeverTookIsInTheReportOfAnImmediateEnd() =
        runTest {
            val rig = MemoryDatagramRig(room = 2)
            val stop = assertIs<com.ditchoom.io.testkit.datagram.RoomControl.Controlled>(rig.room)
            stop.stop()
            val owner = owner()
            val channel = owner.openDatagrams(over = rig.link).opened()
            var sent = 0
            while (channel.send(bytesOf(4)) === DatagramSend.Sent && sent < 100) sent++
            assertEquals(18, sent, "the link took two and the outbox held its 16 slots")
            val report = owner.shutdown(Shutdown.Immediate)
            assertTrue(report is ShutdownReport.Incomplete, "datagrams were left unsent and the report says so")
        }

    @Test
    fun aLinkThatWaitsOnSomethingOfItsOwnIsNotServed() =
        runTest {
            val link =
                object : DatagramLink {
                    override val waits: LinkWaits = LinkWaits.Completions

                    override fun maxPayload(peer: PeerKey) = PayloadLimit.of(100)

                    override fun send(records: SendRecords): SendResult = SendResult.Took(0)

                    override fun receive(into: ReceiveRecords): ReceiveResult = ReceiveResult.Empty

                    override fun close() = LinkClosed.Closed
                }
            val refused = assertIs<DatagramsNotOpened.WaitNotServed>(owner().openDatagrams(over = link).fold({ error("opened") }, { it }))
            assertSame(LinkWaits.Completions, refused.waits)
        }

    @Test
    fun theLinkKeepsTheRulesWhenItIsDrivenByTheChannel() =
        runTest {
            // The channel passes on every wake: the datagrams it receives are the ones the link was given, none twice.
            val rig = MemoryDatagramRig()
            val owner = owner()
            val channel = owner.openDatagrams(over = rig.link).opened()
            val total = 300
            val sum =
                withContext(Dispatchers.Default) {
                    val producer =
                        async {
                            for (n in 1..total) {
                                rig.arrive(1 + n % 50)
                                if (n % 5 == 0) delay(1)
                            }
                        }
                    var count = 0
                    withTimeout(20_000) {
                        while (count < total) {
                            val r = channel.receive { it.payload.remaining }
                            if (r is DatagramReceipt.Received<Int>) count++ else error("ended early: $r")
                        }
                    }
                    producer.await()
                    count
                }
            assertEquals(total, sum)
            assertIs<ShutdownReport.Clean>(owner.shutdown())
        }

    @Test
    fun theRulesOfTheContractReadAsTheyAreAboveTheKit() =
        runTest {
            // The kit's drain helper is public so an outsider's link can be read the way the channel reads it.
            val rig = MemoryDatagramRig()
            rig.arrive(3)
            assertEquals(
                listOf(3),
                DatagramLinkRules.drain(
                    rig.link,
                    com.ditchoom.io.datagram
                        .DatagramInbox(BufferFactory.Default, 4, 64),
                ),
            )
        }
}
