package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What a peer takes of one write that waits is seen ([SendProgress]), and nothing is seen while it takes nothing: on both of this platform's engines. */
abstract class LinuxSendProgressContract internal constructor(
    private val engine: LinuxEngine,
) {
    @Test
    fun whatThePeerTakesOfOneWriteThatWaitsIsSeen() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            withContext(Dispatchers.Default) {
                val listener = engine.listener()
                val accepted = CompletableDeferred<TcpConnection>()
                val clients = listener.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
                val accepting = launch { clients.collect { accepted.complete(it) } }
                val client = engine.connected(Dial("127.0.0.1", listener.port().number))
                val server = accepted.await()
                val whole = BufferFactory.Default.allocate(WHOLE.bytes)
                whole.position(0)
                whole.setLimit(WHOLE)
                val writing = launch { server.write(whole).let { } }
                val turns = Channel<Unit>(Channel.UNLIMITED)
                val reading =
                    launch {
                        var owed = 0
                        client
                            .readEach {
                                owed -= remaining
                                skip()
                                while (owed <= 0) {
                                    turns.receive()
                                    owed += A_TURN
                                }
                            }.let { }
                    }
                try {
                    val progress = assertIs<SendProgress>(server)
                    repeat(4) {
                        while (!server.sendSideIsStill()) delay(5.milliseconds)
                        val before = progress.sendProgress()
                        assertEquals(before, progress.sendProgress(), "the peer takes nothing")
                        turns.send(Unit)
                        while (progress.sendProgress() == before) delay(5.milliseconds)
                    }
                    assertTrue(writing.isActive, "it is one write all the time")
                } finally {
                    reading.cancelAndJoin()
                    client.close()
                    server.abort()
                    writing.join()
                    accepting.cancelAndJoin()
                    listener.close()
                }
            }
        }

    private companion object {
        const val WHOLE = 64 * 1024 * 1024
        const val A_TURN = 4 * 1024 * 1024
    }
}

class EpollSendProgressTests : LinuxSendProgressContract(LinuxEngine.Epoll)

class RingSendProgressTests : LinuxSendProgressContract(LinuxEngine.Ring)
