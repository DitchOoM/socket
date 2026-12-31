@file:OptIn(ExperimentalDatagramApi::class, ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLayer
import com.ditchoom.io.datagram.DatagramReceiver
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.DatagramsTruncated
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.WhenFull
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail

/**
 * A datagram larger than the receive buffer is not handed over cut: whoever parses it would take its beginning for all of it. The next
 * one, which fits, is what the receive answers, on a socket that hears any peer and on one connected to its peer. The caller is told
 * nothing of the one that was dropped; the channel's observer is, of each, whether a receive waited for it or came later.
 */
internal suspend fun assertADatagramThatDoesNotFitIsDroppedNotCut() {
    val ofAny = Recorder(1.MiB, WhenFull.DropOldest)
    val ofOne = Recorder(1.MiB, WhenFull.DropOldest)
    connectionScope {
        val any = bindUdp(BindTo.loopback(LocalPort.Ephemeral), ROOM.bytes, observedBy(ofAny)).channel()
        val one =
            openUdp(
                Dial("127.0.0.1", any.localAddress.port.number),
                receiveBufferSize = ROOM.bytes,
                config = observedBy(ofOne),
            ).channel()

        coroutineScope {
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { any.nextSize() }
            assertEquals(DatagramSend.Sent, one.send(datagramOf(ROOM + 1)))
            assertEquals(DatagramSend.Sent, one.send(datagramOf(ROOM - 1)))
            assertEquals(ROOM - 1, waiting.await(), "any peer")
        }
        assertEquals(DatagramSend.Sent, one.send(datagramOf(ROOM)))
        assertEquals(ROOM, any.nextSize(), "one that fits to the byte")

        val back = one.localAddress.fold({ it }, { fail("the socket names no local address") })
        repeat(2) { assertEquals(DatagramSend.Sent, any.send(back, datagramOf(2 * ROOM))) }
        assertEquals(DatagramSend.Sent, any.send(back, datagramOf(ROOM - 1)))
        assertEquals(ROOM - 1, one.nextSize(), "one peer")
    }
    // The channels closed, so what was summed is told.
    assertEquals(1L, told(ofAny), "any peer")
    assertEquals(2L, told(ofOne), "one peer")
}

private fun observedBy(recorder: Recorder<*>) =
    TransportConfig.Default.withBufferFactory(BufferFactory.deterministic()).observe(DatagramLayer.Warning, recorder)

/** How many cut datagrams the facts [recorder] kept name in all. */
private fun told(recorder: Recorder<*>): Long =
    recorder
        .recording()
        .of(DatagramLayer)
        .map { it.fact }
        .filterIsInstance<DatagramsTruncated>()
        .onEach { assertEquals(ROOM.toLong(), it.slot.inWholeBytes) }
        .sumOf { it.count }

private fun <C> Outcome<C, Failure>.channel(): C = fold({ it }, { fail("no channel: $it") })

private suspend fun DatagramReceiver.nextSize(): Int = assertIs<CopiedReceive.Received>(receiveCopied()).datagram.payload.remaining()

private fun datagramOf(size: Int) =
    BufferFactory.deterministic().allocate(size.bytes).also { buffer ->
        repeat(size) { buffer.writeByte(1) }
        buffer.resetForRead()
    }

private const val ROOM = 64
