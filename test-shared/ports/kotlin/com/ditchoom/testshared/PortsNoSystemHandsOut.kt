package com.ditchoom.testshared

import kotlin.test.fail

/**
 * Ports that no system hands out by itself: Linux draws its ephemeral ports from 32,768 up, macOS, iOS and Windows from 49,152 up. A test that
 * needs a port number more than once (to close a socket and bind again, to dial where nobody listens, to name a port before a server holds it) takes
 * one from here, so that no other process's outgoing connection is given it in between. A port the system chose (`bind(0)`, then read, then close)
 * is not such a port: the system gives it to the next connection that asks. Shared by path (test-shared/ports), not a published artifact.
 */
val PORTS_NO_SYSTEM_HANDS_OUT: IntRange = 12_000..32_000

/**
 * What [bind] made of a port of [PORTS_NO_SYSTEM_HANDS_OUT], for a test that needs one port more than once, held each time from the bind on. A port
 * that another process holds, in either family, is passed over: [bind] closes what it opened there and answers null, and it answers null for nothing
 * else (a refusal for another reason fails the test, so a host that refuses for another reason is not reported as "no port was free").
 */
inline fun <R : Any> onAPortNoSystemHandsOut(bind: (port: Int) -> R?): R {
    repeat(TRIES_OF_A_PORT) { bind(PORTS_NO_SYSTEM_HANDS_OUT.random())?.let { return it } }
    fail("every one of $TRIES_OF_A_PORT ports of $PORTS_NO_SYSTEM_HANDS_OUT answered 'held by another' ([bind] returned null each time)")
}

/** How many ports [onAPortNoSystemHandsOut] tries. */
const val TRIES_OF_A_PORT: Int = 100
