package com.ditchoom.io.loop.testkit.script

import com.ditchoom.io.loop.ChannelLoop
import com.ditchoom.io.loop.LoopThread
import com.ditchoom.io.loop.ReadyOps
import com.ditchoom.io.loop.SelectedKeys
import com.ditchoom.io.loop.SelectorPoller
import com.ditchoom.io.loop.Token
import java.nio.channels.SelectableChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.spi.AbstractSelectableChannel
import java.nio.channels.spi.AbstractSelectionKey
import java.nio.channels.spi.AbstractSelector
import java.nio.channels.spi.SelectorProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.function.Consumer

/** An NIO selector whose every select ends as [playback]'s recording says, for the keys the loop seated as the tokens the recording names. */
class PlaybackSelector(
    private val playback: LoopPlayback,
) : AbstractSelector(SelectorProvider.provider()) {
    private val seated = ArrayList<Key>()

    private inner class Key(
        private val on: SelectableChannel,
        private var wanted: Int,
    ) : AbstractSelectionKey() {
        var ready = 0

        override fun channel(): SelectableChannel = on

        override fun selector(): Selector = this@PlaybackSelector

        override fun interestOps(): Int = wanted

        override fun interestOps(ops: Int): SelectionKey {
            wanted = ops
            return this
        }

        override fun readyOps(): Int = ready
    }

    override fun register(
        ch: AbstractSelectableChannel,
        ops: Int,
        att: Any?,
    ): SelectionKey = Key(ch, ops).also { it.attach(att) }.also(seated::add)

    override fun select(action: Consumer<SelectionKey>): Int {
        var found = 0
        playback.wait { token, ops ->
            val key = seated.last { (it.attachment() as Token).value == token }
            key.ready = ops
            found++
            action.accept(key)
        }
        return found
    }

    override fun select(
        action: Consumer<SelectionKey>,
        timeout: Long,
    ): Int = select(action)

    override fun selectNow(action: Consumer<SelectionKey>): Int = select(action)

    override fun wakeup(): Selector = this

    override fun keys(): Set<SelectionKey> = seated.toSet()

    override fun selectedKeys(): MutableSet<SelectionKey> = throw UnsupportedOperationException("the loops select with a consumer")

    override fun selectNow(): Int = throw UnsupportedOperationException("the loops select with a consumer")

    override fun select(timeout: Long): Int = throw UnsupportedOperationException("the loops select with a consumer")

    override fun select(): Int = throw UnsupportedOperationException("the loops select with a consumer")

    override fun implCloseSelector() = Unit
}

/** The production [ChannelLoop] with its production poller, on [playback]'s answers and clock. */
class PlayedChannelLoop(
    private val playback: LoopPlayback,
) {
    private val ended = CountDownLatch(1)
    val loop: ChannelLoop =
        ChannelLoop(
            name = "played-loop",
            poller = SelectorPoller(SelectedKeys.ByConsumer, ReadyOps.OfKey, PlaybackSelector(playback)),
            clock = ::reading,
            lateBoundNanos = Long.MAX_VALUE,
            threadOf = { name, body ->
                LoopThread(name) {
                    try {
                        body.run()
                    } finally {
                        ended.countDown()
                    }
                }
            },
            recorder = playback.recorder,
        )

    /** What the loop's own thread read last. */
    @Volatile
    private var lastRead = 0L

    /** The loop's thread reads the recording's clock. Any other (a reader of the process's loops) is told the last reading, and takes none from it. */
    private fun reading(): Long =
        if (loop.onLoop) {
            playback.time
                .now()
                .value
                .also { lastRead = it }
        } else {
            lastRead
        }

    /** Runs the loop until the recording is over. */
    fun run() {
        loop.start()
        check(ended.await(BOUND_SECONDS, TimeUnit.SECONDS)) { "the played loop did not end" }
    }

    private companion object {
        /** Only what turns a loop that hangs into a failed test. */
        const val BOUND_SECONDS = 30L
    }
}
