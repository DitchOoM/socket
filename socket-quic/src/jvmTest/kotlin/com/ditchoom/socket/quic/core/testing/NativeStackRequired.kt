package com.ditchoom.socket.quic.core.testing

import com.ditchoom.socket.quic.NetShim
import com.ditchoom.socket.quic.core.ready.NetStack
import com.ditchoom.socket.testkit.skip.SkipGate
import com.ditchoom.socket.testkit.skip.SkipReason
import com.ditchoom.socket.testkit.skip.recordSkip
import org.junit.Assume.assumeTrue
import org.junit.AssumptionViolatedException
import kotlin.reflect.KClass

/** Skips the calling test where this runtime has no `qnet` binding to call: Windows runs the JDK stack. */
internal fun assumeNativeStack() {
    assumeTrue(NO_QNET, testNetStack is NetStack.Native)
}

/**
 * This process's `qnet` binding, taken from the stack the setup lane made: a test reaches `qnet` only through
 * [NetStack.Native]. On the JDK stack (Windows) the calling test is skipped, with the marker the CI inventory counts.
 */
internal fun nativeShim(site: KClass<*>): NetShim =
    when (val stack = testNetStack) {
        is NetStack.Native -> stack.shim
        is NetStack.Jdk -> {
            recordSkip(site, SkipReason.HostBehaviourDiffers(NO_QNET), SkipGate.HostCannotProvideIt("qnet's sockets and poller"))
            throw AssumptionViolatedException(NO_QNET)
        }
    }

private const val NO_QNET = "qnet has no Windows build (src/jni/qnet.c is #ifndef _WIN32), so Windows runs the JDK stack"
