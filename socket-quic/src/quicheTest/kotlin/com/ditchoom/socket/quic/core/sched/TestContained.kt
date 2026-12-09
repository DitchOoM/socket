package com.ditchoom.socket.quic.core.sched

import com.ditchoom.socket.quic.core.udp.Thrown
import kotlinx.coroutines.Runnable

// A file of its own so Android's instrumented tests, which stage the core suites without the rest of quicheTest, get it.

/** What the edge's containment site does for a pool, for pools a test builds. */
internal fun testContained(code: Runnable): Caught =
    try {
        code.run()
        Caught.Clean
    } catch (failure: Throwable) {
        Caught.Threw(Thrown(failure))
    }
