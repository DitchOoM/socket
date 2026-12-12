package com.ditchoom.io

/** Node exposes no `getrlimit`. */
@InternalIoApi
actual fun readDescriptorLimit(): DescriptorLimit = DescriptorLimit.Unreadable

@InternalIoApi
actual fun raiseDescriptorLimit(): DescriptorRaise = DescriptorRaise.NotOurs

@InternalIoApi
actual fun readDescriptorCeiling(): DescriptorCeiling = DescriptorCeiling.Unreadable

// Node names an error by its code ("EMFILE"), not a number: wrapNodeError reads the code.
internal actual fun platformEmfile(): Int = NO_ERRNO

internal actual fun platformEnfile(): Int = NO_ERRNO

private const val NO_ERRNO = Int.MIN_VALUE
