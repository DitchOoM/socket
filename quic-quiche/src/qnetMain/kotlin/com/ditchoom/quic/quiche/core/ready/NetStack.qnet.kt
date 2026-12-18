package com.ditchoom.quic.quiche.core.ready

import com.ditchoom.quic.quiche.CinteropNetShim
import com.ditchoom.quic.quiche.core.time.WaitResolution

/**
 * Kotlin/Native: `qnet` through its cinterop, on every target. Timed waits are held to a millisecond, as on the JVM,
 * so pacing releases alike on every platform.
 */
internal actual fun SetupLaneProof.loadNetStack(): NetStack = NetStack.Native(CinteropNetShim, WaitResolution(1_000_000L))

/** A client's loops run on the process's stack: epoll watches its sockets' descriptors, links' included. */
internal actual fun SetupLaneProof.loadClientNetStack(process: NetStack): NetStack = process
