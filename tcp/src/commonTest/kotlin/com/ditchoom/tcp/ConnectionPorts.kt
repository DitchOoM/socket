package com.ditchoom.tcp

/** The port's number, or -1, which is none, where the system told none. */
internal fun ConnectionPort.number(): Int =
    when (this) {
        is ConnectionPort.Known -> port.number
        ConnectionPort.Unknown -> -1
    }
