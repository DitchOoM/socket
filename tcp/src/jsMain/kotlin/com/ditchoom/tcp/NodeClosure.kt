package com.ditchoom.tcp

import com.ditchoom.transport.ClosedFault

/** Why a Node socket that closed did: after a transmission error, or not. */
internal fun nodeClosure(hadTransmissionError: Boolean): ClosedFault =
    if (hadTransmissionError) ClosedFault.ClosedAfterTransmissionError else ClosedFault.Closed
