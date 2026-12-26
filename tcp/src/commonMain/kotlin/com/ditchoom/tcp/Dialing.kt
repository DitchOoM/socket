package com.ditchoom.tcp

import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TransportException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

// The steps of an open beside a close or a reset, over the claim they share.

/**
 * Runs [dial], which ends with the connection's socket given, and ends it as soon as the connection is closed or reset: no wait of it (a name
 * looked up, a peer that answers nothing) goes on for a connection that is over. Cancelled when the dial was already over, it runs [letGo].
 */
internal suspend fun SocketClaim<*>.dialing(
    letGo: () -> Unit,
    dial: suspend CoroutineScope.() -> Unit,
) {
    val dialed = Job(currentCoroutineContext()[Job])
    try {
        if (dials { dialed.cancel() } == SocketClaim.Given.TooLate) throw closedWhileOpening(SocketOperation.Connect)
        withContext(dialed, dial)
    } catch (cancelled: CancellationException) {
        letGo()
        // The caller's own, or ours: a cut dial fails as closed.
        currentCoroutineContext().ensureActive()
        throw if (dialed.isCancelled) closedWhileOpening(SocketOperation.Connect) else cancelled
    } finally {
        dialed.cancel()
    }
}

/** The last step of an open: a connection that ended while it was set up is not handed over as an open one. */
internal fun SocketClaim<*>.handedOver(during: SocketOperation) {
    if (opened() == SocketClaim.Given.TooLate) throw closedWhileOpening(during)
}

internal fun closedWhileOpening(during: SocketOperation) = TransportException(ClosedFault.ClosedDuring(during))
