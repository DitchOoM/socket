package com.ditchoom.transport

/** Node exposes no `getrlimit`. */
@InternalSocketApi
actual fun readDescriptorLimit(): DescriptorLimit = DescriptorLimit.Unreadable

// Node names an error by its code ("EMFILE"), not a number: wrapNodeError reads the code.
internal actual fun platformEmfile(): Int = NO_ERRNO

internal actual fun platformEnfile(): Int = NO_ERRNO

private const val NO_ERRNO = Int.MIN_VALUE
