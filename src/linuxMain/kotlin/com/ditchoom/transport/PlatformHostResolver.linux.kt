package com.ditchoom.transport

internal actual fun platformHostResolver(): HostResolver = PosixHostResolver
