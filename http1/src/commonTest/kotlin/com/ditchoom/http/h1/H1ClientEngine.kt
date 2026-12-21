package com.ditchoom.http.h1

import com.ditchoom.http.MessageContent
import com.ditchoom.http.RequestHead
import com.ditchoom.http.ResponseEvents
import com.ditchoom.http.h1.testkit.Http1ClientEngine
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Machine

/** `:http1`'s own client, as the engine the `:http1-testkit` suites drive. */
internal class H1ClientEngine(
    private val client: H1Client,
) : Http1ClientEngine,
    Machine by client {
    override fun send(
        request: RequestHead,
        content: MessageContent,
        events: ResponseEvents<ReceivedResponse>,
    ): Begun = client.send(request, content, events)

    override fun upgrade(
        request: RequestHead,
        content: MessageContent,
        events: ResponseEvents<ReceivedResponse>,
        then: Machine,
    ): Begun = client.upgrade(request, content, events, then)

    override fun readiness(): Begun = client.readiness()

    override fun verdict(link: Failure): Failure = client.verdict(link)
}
