package com.ditchoom.transport

import kotlinx.coroutines.CoroutineDispatcher

/**
 * A transport that knows where the clients on it should run their connections when their caller chose nothing: a test's
 * network answers the dispatcher its test steps, so a client's pump work moves with the test's virtual time and not with
 * real threads. A transport of the operating system does not implement it, and a client keeps its own default there.
 */
@InternalSocketApi
interface Pumped {
    /** Where a client of this transport pumps its connections, given the dispatcher [own] it would use otherwise. */
    fun pumpedOn(own: CoroutineDispatcher): CoroutineDispatcher
}
