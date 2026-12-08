package com.ditchoom.socket

import com.ditchoom.socket.internal.io.Leases

/** How many leases the process has open now, for tests of the modules built on this one. */
@InternalSocketApi
fun openLeaseCount(): Int = Leases.openCount()

/** How many slots the process's table made, which only grows: bounded by the most blocks that ever ran at once. */
@InternalSocketApi
fun leaseSlotCount(): Int = Leases.slotCount()
