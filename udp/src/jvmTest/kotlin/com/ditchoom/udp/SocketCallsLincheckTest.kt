package com.ditchoom.udp

import com.ditchoom.transport.datagram.close
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.nio.channels.ClosedChannelException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * [SocketCalls] model checked: socket calls on two threads race a close on a third. [Validate] checks the promise: the
 * channel is closed exactly once, never while a call is inside it, and a call that starts after the close never reaches
 * the channel.
 *
 * [ClosesUnderACall] is the control: a close that closes the channel at once, whatever is in progress. It MUST fail; if
 * it passes, this check no longer reaches a close landing during a call.
 */
abstract class SocketCallsModel {
    private val closes = AtomicInteger()
    private val inside = AtomicInteger()
    private val closedUnderACall = AtomicInteger()
    private val callsAfterClose = AtomicInteger()

    private fun closeChannel() {
        closes.incrementAndGet()
        if (inside.get() != 0) closedUnderACall.incrementAndGet()
    }

    protected interface Calls {
        fun call(body: () -> Unit)

        fun close()
    }

    protected abstract fun calls(closeChannel: () -> Unit): Calls

    private val calls = calls(::closeChannel)

    @Volatile
    private var closeCalled = false

    @Operation
    fun call() {
        try {
            calls.call {
                inside.incrementAndGet()
                if (closes.get() != 0) callsAfterClose.incrementAndGet()
                inside.decrementAndGet()
            }
        } catch (_: ClosedChannelException) {
            // Refused after the close, as promised.
        }
    }

    @Operation
    fun close() {
        closeCalled = true
        calls.close()
    }

    @Validate
    fun closedOnceAndNeverUnderACall() {
        check(closedUnderACall.get() == 0) { "the channel was closed while a call was inside it" }
        check(callsAfterClose.get() == 0) { "a call reached a closed channel" }
        check(closes.get() <= 1) { "the channel was closed ${closes.get()} times" }
        if (closeCalled) check(closes.get() == 1) { "close() was called and every call returned, yet the channel never closed" }
    }
}

class SocketCallsHonestModel : SocketCallsModel() {
    override fun calls(closeChannel: () -> Unit): Calls {
        val real = SocketCalls(closeChannel)
        return object : Calls {
            override fun call(body: () -> Unit) = real.during(body)

            override fun close() = real.close()
        }
    }
}

class ClosesUnderACall : SocketCallsModel() {
    override fun calls(closeChannel: () -> Unit): Calls =
        object : Calls {
            private val closed = AtomicInteger()

            override fun call(body: () -> Unit) {
                if (closed.get() != 0) throw ClosedChannelException()
                body()
            }

            override fun close() {
                if (closed.compareAndSet(0, 1)) closeChannel()
            }
        }
}

private fun options(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(5000)
        .addCustomScenario {
            parallel {
                thread {
                    actor(SocketCallsModel::call)
                    actor(SocketCallsModel::call)
                }
                thread { actor(SocketCallsModel::call) }
                thread { actor(SocketCallsModel::close) }
            }
        }.addCustomScenario {
            parallel {
                thread { actor(SocketCallsModel::call) }
                thread {
                    actor(SocketCallsModel::close)
                    actor(SocketCallsModel::close)
                }
            }
        }

class SocketCallsLincheckTest {
    @Test
    fun aCloseNeverLandsUnderACallAndClosesExactlyOnce() {
        options().check(SocketCallsHonestModel::class.java)
    }

    @Test
    fun aCloseThatClosesAtOnceLandsUnderACall() {
        val failure = assertFailsWith<LincheckAssertionError> { options().check(ClosesUnderACall::class.java) }
        assertContains(failure.message.orEmpty(), "closed while a call was inside it")
    }
}
