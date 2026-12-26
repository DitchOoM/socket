package com.ditchoom.quic.quiche

/** A datagram of [size] bytes does not fit the path as it stands, which carries [maxBytes]. */
internal class QuicDatagramTooLarge(
    val size: Int,
    val maxBytes: Int,
) : IllegalArgumentException("datagram of $size bytes is larger than the $maxBytes the path carries")
