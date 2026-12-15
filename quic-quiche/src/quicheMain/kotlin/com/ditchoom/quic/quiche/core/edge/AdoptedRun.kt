package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.NativeMemoryAccess
import com.ditchoom.buffer.PlatformBuffer

/**
 * A run of a caller's segments that the send queue holds on to: [kept] holds the run's memory out of its pool until it is
 * freed, and the address is the run's own, which a retained slice of it does not answer (a slice made of a pool's run has no
 * native address of its own). Freeing it drops the hold, once.
 */
internal class AdoptedRun(
    private val kept: PlatformBuffer,
    override val nativeAddress: Long,
    override val nativeSize: Long,
) : PlatformBuffer by kept,
    NativeMemoryAccess
