package com.ditchoom.socket.quic

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration

/**
 * Raises the `TimeoutCancellationException` a `ByteStream` read or write raises when its deadline passes. Outside the
 * core, whose own deadlines answer values and never raise a timeout.
 */
internal suspend fun legacyStreamDeadlinePassed(): Nothing = withTimeout(Duration.ZERO) { awaitCancellation() }
