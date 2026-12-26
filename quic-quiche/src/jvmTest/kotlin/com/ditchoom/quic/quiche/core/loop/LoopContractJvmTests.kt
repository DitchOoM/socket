package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.SelectedKeys
import com.ditchoom.io.loop.SelectorPoller
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.testkit.LoopContract
import com.ditchoom.io.loop.testkit.LoopUnderTest
import com.ditchoom.io.loop.testkit.PollSource
import com.ditchoom.io.loop.testkit.PollerContract
import com.ditchoom.quic.quiche.core.ready.NativePoller
import com.ditchoom.quic.quiche.core.ready.PollerOpened
import com.ditchoom.quic.quiche.core.testing.nativeShim
import com.ditchoom.quic.quiche.core.testing.nativeStack
import java.util.function.IntSupplier

/** The socket handle the native poller reads [descriptor] from when it adds the socket. */
internal fun descriptorRef(descriptor: () -> Int): SocketRef = SocketRef(IntSupplier { descriptor() })

private fun nativePoller(site: kotlin.reflect.KClass<*>): Poller =
    when (val opened = NativePoller.open(nativeShim(site), CAPACITY)) {
        is PollerOpened.Opened -> opened.poller
        is PollerOpened.Refused -> throw AssertionError("qnet refused a poller: ${opened.refusal}")
    }

private const val CAPACITY = 64

/** QUIC's native poller (kqueue, epoll) through this JVM's binding (FFM on 21+, JNI below) keeps the poller contract. */
class NativePollerContractTests : PollerContract() {
    override fun poller(): Poller = nativePoller(NativePollerContractTests::class)

    override fun source(poller: Poller): PollSource = QnetSource(nativeStack(NativePollerContractTests::class))
}

/** QUIC's loop keeps the loop contract blocking in the native poller, as it does on Linux, macOS and Android. */
class QuicLoopOnNativePollerContractTests : LoopContract() {
    override fun poller(): Poller = nativePoller(QuicLoopOnNativePollerContractTests::class)

    override fun loop(poller: Poller): LoopUnderTest = QuicLoopUnderTest(poller)
}

/** QUIC's loop keeps the loop contract blocking in the JDK's selector, as it does on Windows. */
class QuicLoopOnSelectorPollerContractTests : LoopContract() {
    override fun poller(): Poller = SelectorPoller(SelectedKeys.ByConsumer)

    override fun loop(poller: Poller): LoopUnderTest = QuicLoopUnderTest(poller)
}
