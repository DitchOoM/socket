package com.ditchoom.http.h1.testkit

import com.ditchoom.http.RequestContent
import com.ditchoom.http.RequestHead
import com.ditchoom.http.ResponseEvents
import com.ditchoom.http.h1.Begun
import com.ditchoom.http.h1.H1Settings
import com.ditchoom.http.h1.ReceivedResponse
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Machine

/**
 * One HTTP/1.1 client connection as a contract drives it: a sans-io [Machine] that is fed the bytes the server sent and writes the
 * bytes the client sends, with the verbs that start an exchange on it. `:http1`'s own engine is `H1Client`; any other engine adapts
 * itself to this and runs the same suites.
 */
interface Http1ClientEngine : Machine {
    /**
     * Begins an exchange of [request] with [content], its response to [events]: [Begun.Busy] while another is in flight,
     * [Begun.Closed] once the connection takes no more. Throws what the engine documents for a request whose framing and content
     * disagree or that may switch protocols (the contracts name those throws by the type `:http1` declares).
     */
    fun send(
        request: RequestHead,
        content: RequestContent,
        events: ResponseEvents<ReceivedResponse>,
    ): Begun

    /**
     * As [send], for a request that may switch protocols (an Upgrade field, or CONNECT): on the switch [events] get the 101 (or 2xx)
     * head and its end, and [then] gets every later byte, opening at the next flush.
     */
    fun upgrade(
        request: RequestHead,
        content: RequestContent,
        events: ResponseEvents<ReceivedResponse>,
        then: Machine,
    ): Begun

    /** What [send] would answer now, starting nothing; inside the exchange's end it is the reuse verdict. */
    fun readiness(): Begun

    /** The connection's verdict on why it ended, given what the link said ([Failure]). */
    fun verdict(link: Failure): Failure
}

/** How an engine makes the client connection a suite drives, with the [settings] the case needs. */
fun interface Http1ClientFactory {
    /** A fresh connection with [settings]. */
    fun create(settings: H1Settings): Http1ClientEngine
}
