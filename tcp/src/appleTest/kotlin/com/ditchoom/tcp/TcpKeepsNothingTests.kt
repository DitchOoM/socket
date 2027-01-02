package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.testshared.Growth
import com.ditchoom.testshared.HandedToObjectiveC
import com.ditchoom.testshared.growthOf
import com.ditchoom.transport.readBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** What a TCP call leaves alive on Network.framework: nothing once it is over, on whichever thread it was made. */
class TcpKeepsNothingTests {
    private val message = BufferFactory.deterministic().allocate(MESSAGE.bytes)

    private suspend fun TcpConnection.say() {
        message.resetForWrite()
        message.position(MESSAGE)
        message.resetForRead()
        writeOrThrow(message, Duration.INFINITE)
    }

    private suspend fun TcpConnection.hear() {
        var got = 0
        while (got < MESSAGE) {
            val part = readBuffer(Duration.INFINITE)
            got += part.remaining()
            (part as? PlatformBuffer)?.freeIfNeeded()
        }
    }

    private suspend fun listening(use: suspend CoroutineScope.(port: Port, accepted: Channel<TcpConnection>) -> Unit) =
        withContext(EmptyCoroutineContext) {
            val server = PlatformTcpListener.allocate()
            val flow = server.bindLoopback()
            val accepted = Channel<TcpConnection>(Channel.UNLIMITED)
            val accepting = launch(Dispatchers.Default) { flow.collect { accepted.send(it.asTestConnection()) } }
            use(server.port(), accepted)
            server.close()
            accepting.cancelAndJoin()
        }

    private suspend fun dial(port: Port): TcpConnection =
        TcpConnection.allocate(TcpConfig.Default).also { it.open(Dial("127.0.0.1", port)) }.asTestConnection()

    private fun rounds(
        name: String,
        on: CoroutineContext,
    ) = runTestNoTimeSkipping(timeout = 60.seconds) {
        lateinit var growth: Growth
        listening { port, accepted ->
            val near = dial(port)
            val far = accepted.receive()
            withContext(on) {
                growth =
                    growthOf(ROUNDS) { rounds ->
                        repeat(rounds) {
                            near.say()
                            far.hear()
                            far.say()
                            near.hear()
                        }
                    }
            }
            near.closeInBackground()
            far.closeInBackground()
        }
        println("[tcp] a round, $name: $growth")
        assertTrue(growth.nothingKept, "two writes and two reads, $name: $growth")
    }

    @Test
    fun writesAndReadsKeepNothing() = rounds("default dispatcher", Dispatchers.Default)

    @Test
    fun writesAndReadsOfABlockedCallerKeepNothing() = rounds("caller's thread", EmptyCoroutineContext)

    /** The timer's thread sleeps between deadlines and never ends. */
    @Test
    fun whatADeadlineHandedToObjectiveCIsGoneOnceItFired() {
        val handed = HandedToObjectiveC()
        AppleDeadlineTimer.arm(1L, Runnable { handed.handOver() })
        assertTrue(handed.goes(), "kept by the timer's thread")
    }

    private companion object {
        const val MESSAGE = 100
        const val ROUNDS = 3_000
    }
}
