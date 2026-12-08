package com.ditchoom.socket.quic.core.observe

/** A recorder for the driver's actions into a small ring nothing reads, for parts built by hand. */
internal fun testDriverActions(): DriverActions = DriverActions(FlightRing(TEST_RING))

private const val TEST_RING = 8
