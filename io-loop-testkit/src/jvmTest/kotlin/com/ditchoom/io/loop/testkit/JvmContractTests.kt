package com.ditchoom.io.loop.testkit

import com.ditchoom.io.loop.ChannelLoop
import com.ditchoom.io.loop.LoopStopped
import com.ditchoom.io.loop.LoopTask
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.SelectedKeys
import com.ditchoom.io.loop.SelectorPoller
import com.ditchoom.io.loop.SocketRef
import kotlinx.coroutines.Runnable
import java.net.InetSocketAddress
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files

/** A connected pair of loopback datagram channels: the selector watches the first, the second fills it. */
private class DatagramSource : PollSource {
    private val watched = DatagramChannel.open().bind(InetSocketAddress("127.0.0.1", 0)).also { it.configureBlocking(false) }

    // Bound to the same address first, so that it gets a port of its own: left to connect, macOS at times gives it the number the watched one
    // has (18 of 251400 pairs), and it then sends to itself.
    private val sender = DatagramChannel.open().bind(InetSocketAddress("127.0.0.1", 0)).connect(watched.localAddress)
    private val scratch = ByteBuffer.allocate(64)

    override val ref: SocketRef = SocketRef(watched)

    override fun fill() {
        sender.write(ByteBuffer.wrap(byteArrayOf(1)))
    }

    override fun drain() {
        while (true) {
            scratch.clear()
            if (watched.receive(scratch) == null) return
        }
    }

    override fun close() {
        sender.close()
        watched.close()
    }
}

/**
 * One end of a Unix socket pair, which is full exactly when its peer reads nothing: a UDP socket is only for as long as its interface takes, and a
 * TCP one as the kernels please.
 */
private class UnixSource : FullSource {
    private val listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX).bind(null)
    private val watched = SocketChannel.open(listener.localAddress).also { it.configureBlocking(false) }
    private val peer = listener.accept().also { it.configureBlocking(false) }
    private val block = ByteBuffer.allocateDirect(64 * 1024)

    override val ref: SocketRef = SocketRef(watched)

    override fun fill() {
        peer.write(ByteBuffer.wrap(byteArrayOf(1)))
    }

    override fun drain() {
        do block.clear() while (watched.read(block) > 0)
    }

    override fun stuff() {
        do block.clear() while (watched.write(block) > 0)
    }

    override fun makeRoom() {
        do block.clear() while (peer.read(block) > 0)
    }

    override fun close() {
        watched.close()
        peer.close()
        val path = (listener.localAddress as UnixDomainSocketAddress).path
        listener.close()
        Files.deleteIfExists(path)
    }
}

/** The JDK selector's poller keeps the poller contract. */
class SelectorPollerContractTests : PollerContract() {
    override fun poller(): Poller = SelectorPoller(SelectedKeys.ByConsumer)

    override fun source(poller: Poller): PollSource = DatagramSource()

    override val capabilities = setOf(PollerCapability.WriteReadiness, PollerCapability.FullSources { UnixSource() })
}

/** The reference loop, on the polling driver over the JDK selector, keeps the loop contract. */
class ReferenceLoopOnSelectorContractTests : LoopContract() {
    override fun poller(): Poller = SelectorPoller(SelectedKeys.ByConsumer)

    override fun loop(poller: Poller): LoopUnderTest = ReferenceLoop(poller).started()
}

/**
 * TCP's channel loop keeps the loop contract through its public face. It makes its own selector, so the rules that count
 * or hold the poller's waits are not verified; it has no stop of its own, so the stop here is a task that throws, which
 * stops it as any failed pass does.
 */
class ChannelLoopContractTests : LoopContract() {
    override val capabilities: Set<LoopCapability> = setOf(LoopCapability.Stops)

    override fun poller(): Poller = SelectorPoller(SelectedKeys.ByConsumer)

    override fun loop(poller: Poller): LoopUnderTest {
        // The loop makes its own selector: the one given is not used.
        poller.close()
        return ChannelLoopUnderTest(ChannelLoop("channel-loop-contract").also { it.start() })
    }
}

private class ChannelLoopUnderTest(
    private val loop: ChannelLoop,
) : LoopUnderTest {
    override fun work(
        onLoop: () -> Unit,
        gone: () -> Unit,
    ): HandedWork {
        val task =
            object : LoopTask() {
                override fun run(loop: ChannelLoop) = onLoop()

                override fun gone(end: LoopStopped) = gone()
            }
        return HandedWork { loop.submit(task) }
    }

    override fun now(): Nanos = loop.now()

    override fun arm(
        due: Nanos,
        action: () -> Unit,
    ): Armed {
        val node = loop.port.arm(due, Runnable { action() })
        return Armed { node.disarm() }
    }

    override fun stop() {
        if (!loop.isRunning) return
        loop.submit(
            object : LoopTask() {
                override fun run(loop: ChannelLoop) = throw StopRequested()

                override fun gone(end: LoopStopped) = Unit
            },
        )
        waitUntil("the channel loop stopped") { !loop.isRunning }
    }

    private class StopRequested : Exception("the contract suite stops the loop")
}
