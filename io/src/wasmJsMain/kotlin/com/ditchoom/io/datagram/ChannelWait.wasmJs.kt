package com.ditchoom.io.datagram

import com.ditchoom.io.InternalIoApi

/** This platform has no selectable channel: no value of this type exists. */
@InternalIoApi
actual class ChannelWait private constructor(
    private val impossible: Nothing,
)
