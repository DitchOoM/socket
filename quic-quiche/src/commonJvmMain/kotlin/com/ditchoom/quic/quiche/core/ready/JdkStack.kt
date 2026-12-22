package com.ditchoom.quic.quiche.core.ready

import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.SelectorPoller
import com.ditchoom.io.loop.selectedKeysOfThisRuntime
import com.ditchoom.quic.quiche.core.time.WaitResolution
import com.ditchoom.quic.quiche.loadNetShim

/** The JVM: [NetStack.Native] wherever `qnet` has a poller (macOS, Linux, Android), [NetStack.Jdk] on Windows. */
internal actual fun SetupLaneProof.loadNetStack(): NetStack =
    if (isWindows()) jdkStackOfThisRuntime() else NetStack.Native(loadNetShim(), MILLISECOND)

/**
 * The JDK stack with the key scan this runtime supports (`Selector.select(Consumer)` where it exists, Android from API
 * 33) and the step its timed waits wake on: Windows' default timer tick of 15.6 ms, a millisecond elsewhere.
 */
internal fun jdkStackOfThisRuntime(): NetStack.Jdk {
    val waits = if (isWindows()) WINDOWS_TIMER_TICK else MILLISECOND
    return NetStack.Jdk(selectedKeysOfThisRuntime(), waits, JdkRuntime())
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
