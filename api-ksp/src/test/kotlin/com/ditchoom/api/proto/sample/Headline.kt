package com.ditchoom.api.proto.sample

import com.ditchoom.api.proto.Ordered

/** One headline the origin pushes. */
data class Headline(
    val title: String,
) : Ordered
