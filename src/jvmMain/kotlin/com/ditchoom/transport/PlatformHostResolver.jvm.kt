package com.ditchoom.transport

internal actual fun platformHostResolver(): HostResolver = JvmHostResolver

internal actual suspend fun networkNow(): AskedOn = onRouteThread(::networkOfThisHost)
