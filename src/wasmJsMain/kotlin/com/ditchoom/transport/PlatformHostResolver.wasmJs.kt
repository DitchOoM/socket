package com.ditchoom.transport

/** WASM has no sockets and no resolver; the answer says so instead of throwing. */
internal actual fun platformHostResolver(): HostResolver = HostResolver { name -> Resolution.Failed(name, ResolveFailure.Unsupported) }

internal actual suspend fun networkNow(): AskedOn = AskedOn.Unseen
