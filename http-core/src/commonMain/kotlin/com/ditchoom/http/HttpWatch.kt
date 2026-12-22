@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http

import com.ditchoom.sansio.Disclosure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.Layer
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Target
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.tell

/**
 * Whether one HTTP connection tells facts, and as which link: [Off] (what a connection nobody observes has: one type check at each
 * trace point, nothing built) or [On], the observer routes of the transport's config with the name the connection's facts share
 * (`h1#4`, `h2#2`, `h3#1`). HTTP/1.1, HTTP/2 and HTTP/3 connections all use it, each with its own layer.
 */
@InternalHttpApi
@ExperimentalHttpApi
public sealed class HttpWatch {
    /** Nothing is told. */
    public object Off : HttpWatch() {
        override fun toString(): String = "HttpWatch.Off"
    }

    /** Facts go to [watch], about the link [at]. */
    public class On internal constructor(
        @PublishedApi internal val watch: Watch.On,
        /** The link the facts are about. */
        public val at: Where.Link,
    ) : HttpWatch() {
        override fun toString(): String = "HttpWatch.On($at)"
    }

    public companion object {
        /** The watch of the connection named [at] under [watch]: [Off] when [watch] is. */
        public fun of(
            watch: Watch,
            at: Where.Link,
        ): HttpWatch =
            when (watch) {
                Watch.Off -> Off
                is Watch.On -> On(watch, at)
            }
    }
}

/**
 * Tells what [make] builds about this connection to every route that takes a fact of [layer] at [level] or finer; with [HttpWatch.Off],
 * or no route that takes it, nothing is built and no clock is read. [level] is the most severe the fact can have.
 */
@ExperimentalHttpApi
@InternalHttpApi
public inline fun HttpWatch.tell(
    layer: Layer<*>,
    level: Level,
    crossinline make: Disclosure.(Where.Link) -> Fact,
) {
    if (this is HttpWatch.On) watch.tell(layer, level) { make(at) }
}

/**
 * Tells what [make] builds, about this connection, to every route that admits it by the fact's own layer and level, for a notable fact;
 * with [HttpWatch.Off] nothing is built. A Debug fact uses the form that names its layer and level.
 */
@ExperimentalHttpApi
@InternalHttpApi
public inline fun HttpWatch.tell(crossinline make: Disclosure.(Where.Link) -> Fact) {
    if (this is HttpWatch.On) watch.tell { make(at) }
}

/** Whether a route takes a fact of [layer] at [level]: for a trace point that must keep state only when somebody watches. */
@ExperimentalHttpApi
@InternalHttpApi
public fun HttpWatch.wants(
    layer: Layer<*>,
    level: Level,
): Boolean = this is HttpWatch.On && watch.wants(layer, level)

/** The target of [request] as a fact shows it: the method, the path, and a query whose values the disclosure hides; no field. */
@ExperimentalHttpApi
@InternalHttpApi
public fun Disclosure.targetOf(request: RequestHead): Target {
    val text = request.target.text
    val cut = text.indexOf('?')
    val path = if (cut < 0) text else text.substring(0, cut)
    val query = if (cut < 0) "" else text.substring(cut + 1)
    return target(Shown(request.method.token), Shown(""), Shown(path), query)
}
