@file:OptIn(InternalIoApi::class, InternalDatagramLoopApi::class, InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.LinkAdded
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/** The way common code comes to an engine and to loops over its links, with no name of a platform in it. */
class EngineOfThisHostTests {
    @Test
    fun aMachineRunsOnTheEngineOfThisHost() =
        runTest {
            val ready = assertIs<EngineFound.Ready>(DatagramEngines.ofThisHost(linkTestFactory))
            val loops = ready.loops(TransportConfig.Default.clocks.monotonic, LoopsOptions.Default.withThreads(2))
            val client = LinkRig(openOn(ready.engine, LinkSpec.of(LinkBind.At(loopback4()), NetworkBinding.DefaultRoute)))
            try {
                val opened = openOn(loops.engine, LinkSpec.of(LinkBind.At(loopback4()), NetworkBinding.DefaultRoute))
                val added = CompletableDeferred<LinkAdded>()
                loops.host(NumberedEcho(1)).post { host, _ -> added.complete(host.add(opened.local, opened.link)) }
                assertSame(LinkAdded.Added, added.await())
                client.queue(opened.local, bytesOf(9))
                client.flush()
                assertEquals(listOf<Byte>(9, 1), client.receive(1).single().second)
            } finally {
                loops.close()
                client.close()
            }
        }
}
