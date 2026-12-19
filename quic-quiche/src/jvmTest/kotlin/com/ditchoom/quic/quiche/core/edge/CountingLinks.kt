@file:OptIn(InternalIoApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.quic.quiche.link.NativeLinks
import com.ditchoom.quic.quiche.link.nativeLinks
import com.ditchoom.udp.DatagramEngine
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.LinkSpec
import com.ditchoom.udp.Opened
import java.util.concurrent.atomic.AtomicInteger

/**
 * The platform's links with each opened link's close counted: a test that sums these with the closes of its shim's descriptors counts
 * a socket's close once whichever lane (link or direct) opened the socket, with no branch on the lane.
 */
internal class CountingLinks {
    private val counted = AtomicInteger()

    /** The links closed so far. */
    val closes: Int get() = counted.get()

    /** The links a stack opens its sockets with: the platform's engine, each of its links counting its close. */
    val links: () -> NativeLinks = {
        val real = nativeLinks()
        if (real !is NativeLinks.Engine) {
            real
        } else {
            NativeLinks.Engine(
                object : DatagramEngine {
                    override fun open(spec: LinkSpec): Opened =
                        when (val opened = real.engine.open(spec)) {
                            is Opened.Link -> opened.copy(link = counting(opened.link))
                            is Opened.Refused -> opened
                        }
                },
                real.probe,
                real.watch,
                real.clients,
            )
        }
    }

    private fun counting(inner: DatagramLink): DatagramLink =
        object : DatagramLink by inner {
            override fun close(): LinkClosed {
                counted.incrementAndGet()
                return inner.close()
            }
        }
}
