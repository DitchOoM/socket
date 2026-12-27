package com.ditchoom.transport

internal actual fun platformHostResolver(): HostResolver = LinuxHostResolver

/** `getaddrinfo`, every record, on a blocking-IO thread the caller can cancel its wait for (see [BlockingHostResolver]). */
private val LinuxHostResolver: HostResolver = blockingLookupResolver({ networkOfThisHost() }, PosixLookup::lookup)
