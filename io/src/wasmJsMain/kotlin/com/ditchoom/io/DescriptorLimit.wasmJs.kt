package com.ditchoom.io

/** A browser has no descriptor limit to read. */
@InternalIoApi
actual fun readDescriptorLimit(): DescriptorLimit = DescriptorLimit.Unreadable

@InternalIoApi
actual fun raiseDescriptorLimit(): DescriptorRaise = DescriptorRaise.NotOurs

@InternalIoApi
actual fun readDescriptorCeiling(): DescriptorCeiling = DescriptorCeiling.Unreadable

// A browser reports no errno.
internal actual fun platformEmfile(): Int = NO_ERRNO

internal actual fun platformEnfile(): Int = NO_ERRNO

private const val NO_ERRNO = Int.MIN_VALUE
