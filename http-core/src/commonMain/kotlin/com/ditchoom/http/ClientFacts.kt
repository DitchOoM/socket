@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http

import com.ditchoom.outcome.End
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Layer
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Where

/** What an HTTP client itself tells the observer of its config, whatever version its connections speak: what it did that no caller asked for. */
@ExperimentalHttpApi
public sealed interface HttpClientObserved : Observed

/** The layer of a client's own facts: `config.observe(HttpClients.at(Level.Info), logger)`. */
@ExperimentalHttpApi
public object HttpClients : Layer<HttpClientObserved>("HttpClients", { it is HttpClientObserved })

/**
 * The client sent a request a second time by itself, on a new connection: the one that had carried requests before ended, with [end], and not
 * one byte of a response had come. Only GET, HEAD and OPTIONS without content are sent again this way (RFC 9110 section 9.2.2), once.
 */
@ExperimentalHttpApi
public class RequestResent
    @InternalHttpApi
    constructor(
        /** The client. */
        override val at: Where.Link,
        public val method: Method,
        public val end: End,
    ) : Fact(),
        HttpClientObserved {
        override val level: Level get() = Level.Info

        override fun write(out: FactWriter) {
            out.put("method", Shown(method.token))
            out.put("end", Shown(end.toString()))
        }
    }

/**
 * A redirect left the origin for [to], and the request's fields [names] stayed behind: they may be secrets, and nobody said that they may go
 * there ([Redirects.Follow.withFieldsAcrossOrigins]). Their values are not told.
 */
@ExperimentalHttpApi
public class RedirectFieldsWithheld
    @InternalHttpApi
    constructor(
        /** The client. */
        override val at: Where.Link,
        public val to: Origin,
        public val names: List<FieldName>,
    ) : Fact(),
        HttpClientObserved {
        override val level: Level get() = Level.Info

        override fun write(out: FactWriter) {
            out.put("to", Shown(to.toString()))
            out.put("names", Shown(names.joinToString(" ") { it.text }))
        }
    }
