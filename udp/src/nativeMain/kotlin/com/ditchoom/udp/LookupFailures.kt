package com.ditchoom.udp

import com.ditchoom.transport.ResolveFailure
import platform.posix.EAI_AGAIN
import platform.posix.EAI_NONAME

/** What a `getaddrinfo` that failed with [code] says of the name. */
internal fun lookupFailureOf(code: Int): ResolveFailure =
    when (code) {
        EAI_NONAME -> ResolveFailure.NotFound
        EAI_AGAIN -> ResolveFailure.TimedOut
        else -> ResolveFailure.Os(code)
    }
