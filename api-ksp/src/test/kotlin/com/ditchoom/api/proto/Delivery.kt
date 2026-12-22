package com.ditchoom.api.proto

/** A message a carrier delivers in order. */
interface Ordered

/** A message a carrier may deliver as a datagram, out of order and unacknowledged. */
interface Datagram

/** A message a carrier redelivers until the peer has taken it. */
interface Redelivered

/** The delivery a message takes on a carrier that has no [Datagram] of its own. */
interface FallsBackTo<out D>
