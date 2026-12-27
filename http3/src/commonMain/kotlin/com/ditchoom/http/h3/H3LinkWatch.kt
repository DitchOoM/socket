@file:OptIn(InternalSocketApi::class, EngineApi::class)

package com.ditchoom.http.h3

import com.ditchoom.http.HttpWatch
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.Watch
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.TransportConfig

/** The watch [config] asks for: [HttpWatch.Off] when it has no observer, else a newly named `h3#N` connection (the number is taken only when watched). */
internal fun h3Watch(config: TransportConfig): HttpWatch =
    when (val watch = config.watch) {
        Watch.Off -> HttpWatch.Off
        is Watch.On -> HttpWatch.of(watch, LinkNames.next("h3"))
    }
