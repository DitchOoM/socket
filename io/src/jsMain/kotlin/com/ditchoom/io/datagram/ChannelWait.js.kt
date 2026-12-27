package com.ditchoom.io.datagram

import com.ditchoom.sansio.EngineApi

/** This platform has no selectable channel: no value of this type exists. */
@EngineApi
actual class ChannelWait private constructor(
    private val impossible: Nothing,
)
