package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.loop.PollHandle
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.socketRefOf
import com.ditchoom.io.loop.testkit.FullSource
import com.ditchoom.io.loop.testkit.LoopContract
import com.ditchoom.io.loop.testkit.LoopUnderTest
import com.ditchoom.io.loop.testkit.PollSource
import com.ditchoom.io.loop.testkit.PollerCapability
import com.ditchoom.io.loop.testkit.PollerContract
import com.ditchoom.quic.quiche.NetShim
import com.ditchoom.quic.quiche.core.ready.NativePoller
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.ready.PollerOpened
import com.ditchoom.quic.quiche.core.testing.testNetStack
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.usePinned
import platform.posix.AF_UNIX
import platform.posix.F_SETFL
import platform.posix.O_NONBLOCK
import platform.posix.SOCK_STREAM
import platform.posix.close
import platform.posix.errno
import platform.posix.fcntl
import platform.posix.read
import platform.posix.socketpair
import platform.posix.write

/** The socket handle the native poller reads [descriptor] from when it adds the socket. */
internal fun descriptorRef(descriptor: () -> Int): SocketRef = socketRefOf { PollHandle.Descriptor(descriptor()) }

private val shim: NetShim
    get() =
        when (val stack = testNetStack) {
            is NetStack.Native -> stack.shim
            is NetStack.Jdk -> throw AssertionError("Kotlin/Native runs the native stack")
        }

private fun nativePoller(): Poller =
    when (val opened = NativePoller.open(shim, 64)) {
        is PollerOpened.Opened -> opened.poller
        is PollerOpened.Refused -> throw AssertionError("qnet refused a poller: ${opened.refusal}")
    }

/** One end of a Unix socket pair, which is full exactly when its peer reads nothing. */
@OptIn(ExperimentalForeignApi::class)
private class PairedSource : FullSource {
    private val block = ByteArray(64 * 1024)
    private val watched: Int
    private val peer: Int

    init {
        val ends =
            memScoped {
                val pair = allocArray<IntVar>(2)
                check(socketpair(AF_UNIX, SOCK_STREAM, 0, pair) == 0) { "no socket pair: errno $errno" }
                pair[0] to pair[1]
            }
        watched = ends.first
        peer = ends.second
        for (fd in listOf(watched, peer)) check(fcntl(fd, F_SETFL, O_NONBLOCK) == 0) { "not made non-blocking: errno $errno" }
    }

    override val ref: SocketRef = descriptorRef { watched }

    override fun fill() {
        check(block.usePinned { write(peer, it.addressOf(0), 1.convert()) }.toInt() == 1) { "the peer could not write: errno $errno" }
    }

    override fun drain() = readAll(watched)

    override fun stuff() = block.usePinned { while (write(watched, it.addressOf(0), block.size.convert()) > 0) Unit }

    override fun makeRoom() = readAll(peer)

    private fun readAll(fd: Int) = block.usePinned { while (read(fd, it.addressOf(0), block.size.convert()) > 0) Unit }

    override fun close() {
        close(watched)
        close(peer)
    }
}

/** QUIC's native poller (kqueue on Apple, epoll on Linux) through cinterop keeps the poller contract. */
class NativePollerContractTests : PollerContract() {
    override fun poller(): Poller = nativePoller()

    override fun source(poller: Poller): PollSource = QnetSource()

    override val capabilities = setOf(PollerCapability.WriteReadiness, PollerCapability.FullSources { PairedSource() })
}

/** QUIC's loop keeps the loop contract on Kotlin/Native, blocking in the native poller. */
class QuicLoopOnNativePollerContractTests : LoopContract() {
    override fun poller(): Poller = nativePoller()

    override fun loop(poller: Poller): LoopUnderTest = QuicLoopUnderTest(poller)
}
