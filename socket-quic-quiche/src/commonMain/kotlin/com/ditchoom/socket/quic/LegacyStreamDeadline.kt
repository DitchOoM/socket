package com.ditchoom.socket.quic

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration

/**
 * Raises the `TimeoutCancellationException` a 4.x `QuicByteStream` deadline raises: the 4.x stream contract, which the
 * core's shims of it keep until the 4.x engine and its types are deleted. Outside the core, whose own deadlines answer
 * values and never raise a timeout.
 */
internal suspend fun legacyStreamDeadlinePassed(): Nothing = withTimeout(Duration.ZERO) { awaitCancellation() }
