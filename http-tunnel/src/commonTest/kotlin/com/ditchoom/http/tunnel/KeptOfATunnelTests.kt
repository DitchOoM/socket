@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class, EngineApi::class)

package com.ditchoom.http.tunnel

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.Authority
import com.ditchoom.http.ProtocolName
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.tunnel.testkit.ScriptedLink
import com.ditchoom.io.drive
import com.ditchoom.io.retainAll
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.testkit.VirtualClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** What a tunnel brought is its reader's to keep, however much more than the connection may hold itself. */
class KeptOfATunnelTests {
    /** The library's own pump over [link], with memory for [HELD] bytes. */
    private class Small(
        private val link: ScriptedLink,
    ) : Transport {
        override val memory: BufferFactory = BufferFactory.managed()
        override val clock: Clock = VirtualClock()

        override suspend fun run(session: Driven): Failure =
            drive(link, session, clock, Limits.Default.withMaxHeldBytes(HELD.bytes), READ.bytes, memory)
    }

    @Test
    fun aTunnelIsKeptWhole() =
        inTest {
            val link = ScriptedLink()
            val scope = CoroutineScope(Job() + Dispatchers.Default)
            val request = TunnelRequest.Upgrade(Authority("example.com"), RequestTarget("/"), ProtocolName.WebSocket)
            val opening = async { Http1Tunnels(Small(link), scope).open(request) }
            link.clientWrites.receive()
            link.peerSends("HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n\r\n")
            val stream = assertIs<TunnelOpen.Opened>(opening.await()).stream
            repeat(PIECES) { link.peerSends("x".repeat(READ)) }
            link.peerFinishes()
            val kept = stream.retainAll(1.MiB).fold({ it }, { throw AssertionError("not kept: $it") })
            assertEquals((PIECES * READ).bytes, kept.size)
            kept.close()
            scope.coroutineContext[Job]!!.cancelAndJoin()
        }

    private companion object {
        const val READ = 1024
        const val HELD = 8 * READ
        const val PIECES = 64
    }
}
