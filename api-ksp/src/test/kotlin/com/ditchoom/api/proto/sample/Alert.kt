package com.ditchoom.api.proto.sample

import com.ditchoom.api.proto.Ordered
import com.ditchoom.api.proto.Redelivered

/** One alert the origin pushes, redelivered until the peer has taken it. */
data class Alert(
    val id: Long,
    val text: String,
) : Ordered,
    Redelivered
