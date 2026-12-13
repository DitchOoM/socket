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
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel

/** A connected pair of loopback datagram channels: the selector watches the first, the second fills it. */
private class DatagramSource : PollSource {
    private val watched = DatagramChannel.open().bind(InetSocketAddress("127.0.0.1", 0)).also { it.configureBlocking(false) }
    private val sender = DatagramChannel.open().connect(watched.localAddress)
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

/** The JDK selector's poller keeps the poller contract. */
class SelectorPollerContractTests : PollerContract() {
    override fun poller(): Poller = SelectorPoller(SelectedKeys.ByConsumer)

    override fun source(poller: Poller): PollSource = DatagramSource()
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
