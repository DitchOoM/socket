package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.quic.quiche.NetShim
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.testkit.skip.SkipGate
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import org.junit.Assume.assumeTrue
import org.junit.AssumptionViolatedException
import kotlin.reflect.KClass

/** Skips the calling test where this runtime has no `qnet` binding to call: Windows runs the JDK stack. */
internal fun assumeNativeStack() {
    assumeTrue(NO_QNET, testNetStack is NetStack.Native)
}

/**
 * This process's native stack, as the setup lane made it: a test reaches `qnet` only through [NetStack.Native]. On the JDK stack
 * (Windows) the calling test is skipped, with the marker the CI inventory counts.
 */
internal fun nativeStack(site: KClass<*>): NetStack.Native =
    when (val stack = testNetStack) {
        is NetStack.Native -> stack
        is NetStack.Jdk -> {
            recordSkip(site, SkipReason.HostBehaviourDiffers(NO_QNET), SkipGate.HostCannotProvideIt("qnet's sockets and poller"))
            throw AssumptionViolatedException(NO_QNET)
        }
    }

/** The `qnet` binding of this process's native stack ([nativeStack]). */
internal fun nativeShim(site: KClass<*>): NetShim = nativeStack(site).shim

private const val NO_QNET = "qnet has no Windows build (udp-natives/src/qnet/qnet.c is #ifndef _WIN32), so Windows runs the JDK stack"
