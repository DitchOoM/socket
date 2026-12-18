package com.ditchoom.quic.quiche.core.ready

import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.SelectedKeys
import com.ditchoom.io.loop.SelectorPoller
import com.ditchoom.quic.quiche.core.time.WaitResolution
import com.ditchoom.quic.quiche.loadNetShim
import java.nio.channels.Selector
import java.util.function.Consumer

/** The JVM: [NetStack.Native] wherever `qnet` has a poller (macOS, Linux, Android), [NetStack.Jdk] on Windows. */
internal actual fun SetupLaneProof.loadNetStack(): NetStack =
    if (isWindows()) jdkStackOfThisRuntime() else NetStack.Native(loadNetShim(), MILLISECOND)

/**
 * The stack a client's loops run on: a client's sockets are links of the JDK engine ([ClientIo.Link]), whose channels the
 * JDK's selector watches, so its loops are [NetStack.Jdk] where the process's stack is [NetStack.Native] (`qnet` watches
 * descriptors it opened itself). A server's stays the process's. [ClientIo.Direct] keeps the client on the process's stack.
 */
internal actual fun SetupLaneProof.loadClientNetStack(process: NetStack): NetStack =
    when (process) {
        is NetStack.Jdk -> process
        is NetStack.Native ->
            when (clientIoOfThisProcess()) {
                ClientIo.Link -> jdkStackOfThisRuntime()
                ClientIo.Direct -> process
            }
    }

/**
 * The JDK stack with the key scan this runtime supports (`Selector.select(Consumer)` where it exists, Android from API
 * 33) and the step its timed waits wake on: Windows' default timer tick of 15.6 ms, a millisecond elsewhere.
 */
internal fun jdkStackOfThisRuntime(): NetStack.Jdk {
    val consumerForm =
        Selector::class.java.methods.any {
            it.name == "select" &&
                it.parameterTypes.size == 1 &&
                it.parameterTypes[0] == Consumer::class.java
        }
    val waits = if (isWindows()) WINDOWS_TIMER_TICK else MILLISECOND
    return NetStack.Jdk(if (consumerForm) SelectedKeys.ByConsumer else SelectedKeys.BySet, waits, JdkRuntime())
}

/** Made only here, on a JVM. */
internal actual class JdkRuntime

internal actual fun jdkPoller(stack: NetStack.Jdk): Poller = SelectorPoller(stack.scan)

private fun isWindows(): Boolean = System.getProperty("os.name").lowercase().contains("win")

/** Windows wakes a timed wait on its 64 Hz timer tick (15.625 ms) unless something raised the timer resolution. */
private val WINDOWS_TIMER_TICK = WaitResolution(16_000_000L)

/**
 * A millisecond: the selector's unit, and what the native poller is held to as well, so pacing releases the same on
 * either stack (kqueue and epoll_pwait2 time in nanoseconds; plain epoll_wait in milliseconds).
 */
private val MILLISECOND = WaitResolution(1_000_000L)
