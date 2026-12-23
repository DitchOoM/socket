package com.ditchoom.tcp

import com.ditchoom.transport.IoFault
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TransportException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.AtomicReference

/**
 * The state handler of one client connection, installed before it starts and never replaced: a `failed` reaches
 * [release] whenever it arrives, before the connect settles or long after (Network.framework delivers state changes on a
 * concurrent queue and does not replay the current state to a handler installed later, so a handler swapped in after `ready`
 * could miss one). It holds the connect's continuation only until the connect settles, so a socket the caller drops stays
 * collectable.
 */
internal class ConnectStates(
    private val release: NwConnectionRelease,
    private val trace: NwStateTrace,
) {
    private sealed interface Connect {
        data object NotStarted : Connect

        class Awaiting(
            val continuation: CancellableContinuation<Unit>,
            val refusal: (errorDomain: Int, errorCode: Int, errorDesc: String?) -> Throwable,
        ) : Connect

        data object Settled : Connect

        /** The socket closed while the connect was under way: it ends with a failure whenever it is awaited, started or not. */
        data object Interrupted : Connect
    }

    private val connect = AtomicReference<Connect>(Connect.NotStarted)

    /**
     * Suspends until the connection is ready; a waiting, failed or cancelled one resumes with its error, a waiting or failed one
     * with what [refusal] makes of the error domain, code and description. [start] begins the connection.
     */
    suspend fun awaitReady(
        refusal: (errorDomain: Int, errorCode: Int, errorDesc: String?) -> Throwable,
        start: () -> Unit,
    ) = suspendCancellableCoroutine<Unit> { continuation ->
        val awaiting = Connect.Awaiting(continuation, refusal)
        while (true) {
            val current = connect.value
            if (current === Connect.Interrupted) {
                continuation.resumeWith(Result.failure(TransportException(IoFault.ConnectCancelled)))
                return@suspendCancellableCoroutine
            }
            if (connect.compareAndSet(current, awaiting)) break
        }
        start()
        trace.mark("started")
    }

    /**
     * The socket closed during the connect: a connect awaiting is failed now, one not yet awaited fails when it is. Network.framework
     * answers a connection cancelled before it was started with nothing, so the connect cannot wait for an answer to the cancel.
     */
    fun interrupt() {
        while (true) {
            when (val current = connect.value) {
                Connect.NotStarted -> if (connect.compareAndSet(current, Connect.Interrupted)) return
                is Connect.Awaiting ->
                    if (connect.compareAndSet(current, Connect.Settled)) {
                        current.continuation.resumeWith(Result.failure(TransportException(IoFault.ConnectCancelled)))
                        return
                    }
                Connect.Settled, Connect.Interrupted -> return
            }
        }
    }

    /** A state change: 1 waiting, 3 ready, 4 failed, 5 cancelled (Network.framework's `nw_connection_state_t`). */
    fun onState(
        state: Int,
        errorDomain: Int,
        errorCode: Int,
        errorDesc: String?,
        nwEntryNs: Long,
    ) {
        trace.connectionState("client", state, errorDomain, errorCode, errorDesc, nwEntryNs)
        if (state ==
            STATE_FAILED
        ) {
            release.failed(
                NWSocketWrapper.mapSocketException(errorDomain, errorDesc, WhileDialing.Not(SocketOperation.Write), errorCode),
            )
        }
        if (state != STATE_READY && state != STATE_WAITING && state != STATE_FAILED && state != STATE_CANCELLED) return
        // Two state changes can run at once (a TLS `waiting`, then the `cancelled` our own cleanup causes): one settles.
        val awaiting = connect.value as? Connect.Awaiting ?: return
        if (!connect.compareAndSet(awaiting, Connect.Settled)) return
        awaiting.continuation.resumeWith(
            when (state) {
                STATE_READY -> Result.success(Unit)
                // waiting or failed: the user's settings first, since a denied app also sees no route
                STATE_WAITING, STATE_FAILED -> Result.failure(awaiting.refusal(errorDomain, errorCode, errorDesc))
                else ->
                    Result.failure(
                        TransportException(
                            if (errorDesc ==
                                null
                            ) {
                                IoFault.ConnectCancelled
                            } else {
                                IoFault.Unmapped(
                                    SocketOperation.Connect,
                                    PlatformCode.Nw(errorDomain, errorCode),
                                    PlatformDetail.Text(errorDesc),
                                )
                            },
                        ),
                    )
            },
        )
    }

    private companion object {
        const val STATE_WAITING = 1
        const val STATE_READY = 3
        const val STATE_FAILED = 4
        const val STATE_CANCELLED = 5
    }
}
