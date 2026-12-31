package com.ditchoom.http.server

import com.ditchoom.http.Responded
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** The bound server with [handler] served beside the test, which goes on as its client; it ends as the server does. An app's block just calls `serve`. */
internal fun <E : ServerExchange, F : Failure> Outcome<HttpListener<E>, F>.servedBy(
    handler: suspend E.() -> Responded,
): Outcome<HttpListener<E>, F> {
    fold({ server -> CoroutineScope(SupervisorJob() + Dispatchers.Unconfined).launch { server.serve(handler = handler) } }, { })
    return this
}
