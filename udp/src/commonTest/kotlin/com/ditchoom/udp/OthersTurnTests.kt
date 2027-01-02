package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.datagram.receive
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertTrue

/** A receiver whose datagrams are all queued already shares its thread with the coroutines beside it. */
@OptIn(ExperimentalDatagramApi::class)
class OthersTurnTests {
    @Test
    fun aReceiverThatAlwaysFindsADatagramGivesItsThreadUp() =
        runTest {
            withContext(Dispatchers.Default.limitedParallelism(1)) {
                val here = BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral)
                val receiver = UdpSocket.bind(here)
                val sender = UdpSocket.bind(here)
                val payload = BufferFactory.Default.allocate(8.bytes)
                payload.writeLong(7)
                payload.resetForRead()
                try {
                    repeat(DATAGRAMS) { sender.send(receiver.localAddress, payload) }
                    var received = 0
                    val receiving =
                        launch {
                            while (received < DATAGRAMS) {
                                receiver.receive { }
                                received++
                            }
                        }
                    while (received == 0) yield()
                    assertTrue(received < DATAGRAMS, "the receiver kept its thread for all of its $received datagrams")
                    receiving.cancelAndJoin()
                } finally {
                    payload.freeIfNeeded()
                    sender.close()
                    receiver.close()
                }
            }
        }

    private companion object {
        /** More than two runs of 64, and few enough for any socket's queue. */
        const val DATAGRAMS = 150
    }
}
