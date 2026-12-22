@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLayer
import com.ditchoom.io.datagram.LinkBindRefused
import com.ditchoom.io.datagram.LinkOpened
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.tell

/**
 * Tells what opening [spec]'s socket came to ([LinkOpened] with what the system granted, or [LinkBindRefused] with why), to the
 * watch [spec] names, and answers the same [Opened]. Every engine ends its `open` with it, so every engine tells the same facts;
 * with [com.ditchoom.sansio.Watch.Off] it costs one type check.
 */
@InternalDatagramLoopApi
internal fun Opened.told(spec: LinkSpec): Opened {
    when (this) {
        is Opened.Link ->
            spec.watch.tell(
                DatagramLayer,
                Level.Info,
            ) { LinkOpened(local, granted, link.capability.send, link.capability.receive, spec.at) }
        is Opened.Refused -> spec.watch.tell(DatagramLayer, Level.Warning) { LinkBindRefused(spec.bind.address(), refusal, spec.at) }
    }
    return this
}
