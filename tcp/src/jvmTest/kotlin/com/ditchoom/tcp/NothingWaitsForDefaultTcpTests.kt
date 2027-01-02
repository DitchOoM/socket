@file:OptIn(InternalSocketApi::class, InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.ByteOut
import com.ditchoom.io.ChunkedSends
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.ownWork
import com.ditchoom.io.queue
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.sansio.spreadsOverThreads
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.HeldDefault
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** TCP goes on while `Dispatchers.Default` runs nothing ([HeldDefault]): no hop of the library's own waits for it. */
class NothingWaitsForDefaultTcpTests {
    private fun wired(test: suspend CoroutineScope.(Wire) -> Unit) =
        // The accept loop of the fixture is the test's own, on Default: it has accepted before Default is held.
        recordedBlocking {
            val wire = Wire(leakedConfig())
            wire.open()
            try {
                HeldDefault.during { recordedBlocking { withTimeout(HANG_GUARD) { test(wire) } } }
            } finally {
                wire.close()
            }
        }

    @Test
    fun aFrameThatIsDecodedOnAWorkerIsAnswered() =
        wired { wire ->
            val view = TickCodec()
            wire.served.receiveFrames<Tick, PlainTickCodec>(PlainTickCodec(view)) { t: Tick, reply -> reply.queue(t, view) }
            wire.client.write(tick(1, 24), view).orReturn { error("send $it") }
            assertEquals(1, oneId(wire.client.asTestConnection(), view))
        }

    @Test
    fun aValueTooLargeForARunIsWritten() =
        wired { wire ->
            val codec = TickCodec()
            val sending = launch(Dispatchers.IO) { wire.client.queue(tick(1, LARGE), codec).orReturn { error("send $it") } }
            assertEquals(1, oneId(wire.served, codec))
            sending.join()
        }

    @Test
    fun whatIsOwedAtTheCloseIsWritten() =
        wired { wire ->
            val codec = TickCodec()
            // The writer's dispatcher keeps the flush for ever: the value is owed when the close comes, and only the close writes it.
            val sends = (wire.client as ByteOut).scopedSends as ChunkedSends
            sends.appendNow(codec, tick(1, 24), KeepsEverything)
            wire.client.close()
            assertEquals(1, oneId(wire.served, codec))
        }

    @Test
    fun aPumpOnTheLibrarysThreadsTakesTurnsOnOneOfThem() = assertTrue(spreadsOverThreads(ownWork))

    private fun tick(
        id: Int,
        payload: Int,
    ) = Tick().also {
        it.id = id
        it.payload = payload
    }

    private suspend fun oneId(
        from: TcpConnection,
        codec: TickCodec,
    ): Int {
        var id = 0
        from.read(codec) { t: Tick -> id = t.id }.orReturn { error("read failed: $it") }
        return id
    }

    private object KeepsEverything : CoroutineDispatcher() {
        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = Unit
    }

    private companion object {
        const val LARGE = 300_000

        /** Not a time the test measures: how long a test that would hang waits before it is red. */
        val HANG_GUARD = 20.seconds
    }
}
