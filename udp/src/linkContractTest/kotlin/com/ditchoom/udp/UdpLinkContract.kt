@file:OptIn(InternalIoApi::class, InternalDatagramLoopApi::class, InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramOutbox
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.testkit.datagram.DatagramLinkContract
import com.ditchoom.io.testkit.datagram.DatagramLinkRig
import com.ditchoom.io.testkit.datagram.LinkNews
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Put
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.time.Duration

/**
 * The contract an outsider runs against a link of their own (`:io-testkit`'s [DatagramLinkContract]), run on our own UDP links on
 * real loopback sockets: the wait is the loop's own ([waiterFor]: a selector, qnet's poller), and the peer is a second link of the same engine.
 */
internal abstract class UdpLinkContract : DatagramLinkContract() {
    protected abstract val engine: DatagramEngine

    override suspend fun rig(): DatagramLinkRig = UdpRig(engine)
}

@OptIn(ExperimentalAtomicApi::class)
private class UdpRig(
    engine: DatagramEngine,
) : DatagramLinkRig {
    private val under = openOn(engine, specOf(loopback4()))
    private val other = openOn(engine, specOf(loopback4()))
    override val link: DatagramLink = under.link
    override val memory: BufferFactory = linkTestFactory
    private val waiter = waiterFor(link)
    private val out = DatagramOutbox(other.link, linkTestFactory, 4, 2048)
    private val told = AtomicInt(0)

    override val news: LinkNews =
        object : LinkNews {
            override fun told(): Int = told.load()

            override suspend fun after(
                seen: Int,
                within: Duration,
            ): Boolean {
                if (told.load() > seen) return true
                return withContext(Dispatchers.Default) {
                    var timedOut = false
                    val timer =
                        async {
                            delay(within)
                            timedOut = true
                            waiter.wake()
                        }
                    waiter.awaitReadableOrWoken()
                    timer.cancel()
                    if (!timedOut) told.incrementAndFetch()
                    !timedOut
                }
            }
        }

    // The loop that owns a socket link wakes its own wait when it closes the link (the waiter's `wake`): the rule is the loop's.
    override val closeWakesItself: Boolean = false

    override fun arrive(size: Int) {
        val payload = linkTestFactory.allocate(size.coerceAtLeast(1).bytes)
        for (i in 0 until size) payload[i] = (i and 0x7F).toByte()
        payload.setLimit(size)
        check(out.put(under.local, PeerKey.Unknown, payload) == Put.Taken)
        val sent = other.link.send(out)
        check(sent is SendResult.Took && sent.count == 1) { "the peer's send: $sent" }
        out.consume(sent.count)
        payload.freeNativeMemory()
    }

    override fun peerTook(): Int = 0

    override fun dispose() {
        waiter.close()
        link.close().let { }
        other.link.close().let { }
    }
}
