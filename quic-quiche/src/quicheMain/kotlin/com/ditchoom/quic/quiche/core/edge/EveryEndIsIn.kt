package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.core.stream.Endings
import com.ditchoom.quic.quiche.core.stream.SendBook
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Runnable

/**
 * Once the connection ended and told every queue: returns when what each of them held is in this book, the ones another thread was ending just
 * then too. It waits for those few steps alone and never for a sending call: an encoder may itself wait for the report that asks this.
 */
internal suspend fun SendBook.everyEndIsIn() {
    if (endings() == Endings.AllIn) return
    val done = CompletableDeferred<Unit>()
    awaits(Runnable { done.complete(Unit) })
    done.await()
}
