package com.ditchoom.io.loop

import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The JDK's selector over a socket that takes no more and holds something unread. A Unix socket pair is full exactly when its peer reads
 * nothing; a UDP socket only for as long as its interface takes, and a TCP one as the kernels please.
 */
class SelectorFullSocketTests {
    @Test
    fun aFullSocketWatchedForRoomAloneLetsTheLoopSleepAndTellsOfTheRoom() {
        val poller = SelectorPoller(SelectedKeys.ByConsumer)
        val listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX).bind(null)
        val full = SocketChannel.open(listener.localAddress)
        val peer = listener.accept()
        try {
            full.configureBlocking(false)
            val block = ByteBuffer.allocateDirect(64 * 1024)
            while (full.write(block) > 0) block.clear()
            peer.write(ByteBuffer.wrap(byteArrayOf(1)))
            poller.add(SocketRef(full), TOKEN)

            fun wait(millis: Long): WakeCause {
                val now = Nanos(System.nanoTime())
                return poller.await(NextDue.at(now.value + millis * 1_000_000), ReadyTokens(4), now)
            }
            assertEquals(WakeCause.Readable, wait(5_000), "it holds something")
            poller.interest(TOKEN, WriteInterest.Wanted)
            assertEquals(WakeCause.Readable, wait(5_000), "what it holds ends every wait, though it is full")
            poller.interest(TOKEN, WriteInterest.Alone)
            assertEquals(WakeCause.Deadline, wait(100), "nothing to do until there is room")
            peer.configureBlocking(false)
            val until = System.nanoTime() + 5_000_000_000L
            var woke = WakeCause.Deadline
            while (woke == WakeCause.Deadline && System.nanoTime() < until) {
                do block.clear() while (peer.read(block) > 0)
                woke = wait(10)
            }
            assertEquals(WakeCause.Writable, woke, "there is room")
            poller.interest(TOKEN, WriteInterest.None)
            assertEquals(WakeCause.Readable, wait(5_000), "read again")
        } finally {
            poller.close()
            full.close()
            peer.close()
            val path = (listener.localAddress as UnixDomainSocketAddress).path
            listener.close()
            Files.deleteIfExists(path)
        }
    }

    private companion object {
        const val TOKEN = 3
    }
}
