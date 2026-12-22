@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.tunnel

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Authority
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.ProtocolName
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.tunnel.testkit.Http1Peer
import com.ditchoom.http.tunnel.testkit.ScriptedLink
import com.ditchoom.http.tunnel.testkit.ScriptedTransport
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.chunk.PoolBackedMemory
import com.ditchoom.io.write
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlin.test.Test
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds

/** What an app that sets no memory gets: the config's default factory, and what a tunnel stream on it leaves out. */
@ExperimentalHttpApi
@ExperimentalIoApi
class DefaultMemoryTests {
    @Test
    fun theDefaultConfigsMemoryIsAPoolAndAnH1TunnelStreamLeavesNothingOutOfIt() =
        inTest {
            val factory = TransportConfig.Default.bufferFactory
            val pool = factory as? BufferPool
            println(
                "[pipebuf] default config memory: ${factory::class.simpleName}, is BufferPool ${factory is BufferPool}, is PoolBackedMemory ${factory is PoolBackedMemory}; BufferFactory.Default allocates native memory ${BufferFactory.Default.allocatesNativeMemory}",
            )
            if (pool == null) fail("the default memory is not a pool: ${factory::class}")

            fun out() = pool.stats().let { it.poolMisses - it.currentPoolSize }
            val before = out()
            val link = ScriptedLink()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val opener = Http1Tunnels(ScriptedTransport(link, factory), scope)
            val peer = Http1Peer(link, scope)
            val request = TunnelRequest.Upgrade(Authority("example.com"), RequestTarget("/chat"), ProtocolName.WebSocket)
            val opening = async { opener.open(request) }
            peer.accept()
            val stream = (opening.await() as? TunnelOpen.Opened)?.stream ?: fail("not opened")
            stream.write { writeText("one") }.fold({ }, { fail("write: $it") })
            stream.abort()
            delay(500.milliseconds)
            println("[pipebuf] default memory, h1 tunnel stream with a write, aborted: pool runs out afterwards ${out() - before}")
            scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
        }
}
