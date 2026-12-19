package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.address.Dial
import com.ditchoom.io.loop.PollHandle
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.socketRefOf
import com.ditchoom.io.loop.testkit.LoopContract
import com.ditchoom.io.loop.testkit.LoopUnderTest
import com.ditchoom.io.loop.testkit.PollSource
import com.ditchoom.io.loop.testkit.PollerContract
import com.ditchoom.quic.quiche.NetShim
import com.ditchoom.quic.quiche.core.ready.NativePoller
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.ready.PollerOpened
import com.ditchoom.quic.quiche.core.testing.testNetStack

/** The socket handle the native poller reads [descriptor] from when it adds the socket. */
internal fun descriptorRef(descriptor: () -> Int): SocketRef = socketRefOf { PollHandle.Descriptor(descriptor()) }

private val shim: NetShim
    get() =
        when (val stack = testNetStack) {
            is NetStack.Native -> stack.shim
            is NetStack.Jdk -> throw AssertionError("Kotlin/Native runs the native stack")
        }

private fun nativePoller(): Poller =
    when (val opened = NativePoller.open(Dial(64, shim))) {
        is PollerOpened.Opened -> opened.poller
        is PollerOpened.Refused -> throw AssertionError("qnet refused a poller: ${opened.refusal}")
    }

/** QUIC's native poller (kqueue on Apple, epoll on Linux) through cinterop keeps the poller contract. */
class NativePollerContractTests : PollerContract() {
    override fun poller(): Poller = nativePoller()

    override fun source(poller: Poller): PollSource = QnetSource(shim)
}

/** QUIC's loop keeps the loop contract on Kotlin/Native, blocking in the native poller. */
class QuicLoopOnNativePollerContractTests : LoopContract() {
    override fun poller(): Poller = nativePoller()

    override fun loop(poller: Poller): LoopUnderTest = QuicLoopUnderTest(poller)
}
