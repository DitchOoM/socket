@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.http.h3

import com.ditchoom.sansio.Disclosure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.tell
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.TransportConfig

/**
 * Whether an HTTP/3 connection tells its config's observer anything: [Off] (one type check at each place that could tell,
 * nothing built) or [On], which names the connection (`h3#4`) and offers each fact to the config's observer lane.
 */
internal sealed class H3Watch {
    object Off : H3Watch() {
        override fun toString(): String = "H3Watch.Off"
    }

    class On(
        val watch: Watch.On,
        val link: Where.Link,
    ) : H3Watch() {
        override fun toString(): String = "H3Watch.On($link)"
    }

    companion object {
        /** The watch [config] asks for: [Off] when it has no observer, else a newly named connection. */
        fun of(config: TransportConfig): H3Watch =
            when (val watch = config.watch) {
                Watch.Off -> Off
                is Watch.On -> On(watch, LinkNames.next("h3"))
            }
    }
}

/** Tells what [make] builds, about this connection, as its observer's disclosure decides; with [H3Watch.Off] nothing is built. */
internal inline fun H3Watch.tell(make: Disclosure.(Where.Link) -> Fact) {
    if (this is H3Watch.On) watch.tell { make(link) }
}

/** The stream [id] of this connection, as a fact names it. */
internal fun H3Watch.On.stream(id: Long): Where.Stream = Where.Stream(link, id)
