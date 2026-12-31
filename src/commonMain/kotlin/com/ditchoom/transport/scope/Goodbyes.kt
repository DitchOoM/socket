package com.ditchoom.transport

import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job

/**
 * The goodbye a server owes every live connection when it stops accepting, whoever owns the connection: said once to each, also to one
 * that joins after that. Any thread, no lock.
 */
@InternalSocketApi
class Goodbyes {
    private val stopping = Job()

    /** One child for each goodbye that is on its way. */
    private val owed = Job()

    /**
     * A live connection: [tell] begins its goodbye without waiting, and completes what it is given once that was said. Dispose it when the
     * connection is over.
     */
    fun joined(tell: (said: CompletableJob) -> Unit): DisposableHandle = stopping.invokeOnCompletion { tell(Job(owed)) }

    /** Every connection says goodbye, at the same time; returns once each was told. A second call waits for the same. */
    suspend fun sayToAll() {
        stopping.complete()
        owed.complete()
        owed.join()
    }
}
