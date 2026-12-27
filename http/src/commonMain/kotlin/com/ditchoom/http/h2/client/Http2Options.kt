package com.ditchoom.http.h2.client

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.client.defaultPump
import com.ditchoom.http.h2.H2Settings
import com.ditchoom.io.Deadline
import kotlinx.coroutines.CoroutineDispatcher
import kotlin.time.Duration.Companion.seconds

/**
 * What one HTTP/2 client connection is told: the protocol's [settings] (what it advertises and bounds), how long a request waits
 * for a stream slot ([slotWait]), how long a body write waits for the peer's flow-control window ([writePolicy]), how long a call waits for
 * its response ([readPolicy]), and where the connection is pumped ([dispatcher]). Built from [Default] with one
 * `with…` per field.
 *
 * Answers that are not read hold up only their own streams: the connection's transport may hold what the windows of [settings] need, 130 MiB
 * with the defaults. A `TransportConfig.heldBytes` its caller set below that stays the bound: once unread answers fill it, nothing of the
 * connection is read until some of them is.
 */
@ExperimentalHttpApi
public class Http2Options private constructor(
    public val settings: H2Settings,
    public val slotWait: Deadline,
    public val writePolicy: Deadline,
    /**
     * How long [Http2Call.response] waits for the head of the response: one wait in all, which interim heads, pings and parts of a head do not
     * start again. And how long each read of the content waits, when the read names no other policy: in all for that read, so content that
     * keeps coming is never late, however long it takes together.
     */
    public val readPolicy: Deadline,
    /**
     * Where the connection is pumped, and where its lane runs. Never a main dispatcher. The default, on the JVM and Android, is
     * the library's pump threads, one per connection for life; elsewhere `Dispatchers.Default`, one task at a time.
     */
    public val dispatcher: CoroutineDispatcher,
) {
    public fun withSettings(settings: H2Settings): Http2Options = Http2Options(settings, slotWait, writePolicy, readPolicy, dispatcher)

    /** A request that finds every stream the connection may run in use waits this long, then fails `Busy(HttpBusy.Streams)`. */
    public fun withSlotWait(wait: Deadline): Http2Options = Http2Options(settings, wait, writePolicy, readPolicy, dispatcher)

    public fun withWritePolicy(policy: Deadline): Http2Options = Http2Options(settings, slotWait, policy, readPolicy, dispatcher)

    public fun withReadPolicy(policy: Deadline): Http2Options = Http2Options(settings, slotWait, writePolicy, policy, dispatcher)

    /** These options with [dispatcher]. A thread of your own is closed after every connection on it: what waits on a closed one may never go on. */
    public fun withDispatcher(dispatcher: CoroutineDispatcher): Http2Options =
        Http2Options(settings, slotWait, writePolicy, readPolicy, dispatcher)

    override fun toString(): String = "Http2Options($settings, slotWait=$slotWait, writePolicy=$writePolicy, readPolicy=$readPolicy)"

    public companion object {
        /** [H2Settings.Default], thirty seconds for a stream slot, no bound on a window wait or a read. */
        public val Default: Http2Options =
            Http2Options(H2Settings.Default, Deadline.Within(30.seconds), Deadline.UntilClosed, Deadline.UntilClosed, defaultPump())
    }
}
