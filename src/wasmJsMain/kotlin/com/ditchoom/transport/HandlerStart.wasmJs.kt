package com.ditchoom.transport

import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn

/** The standard library's start: not measured here yet (see the design note suspend-handler-on-loop-2026-12-18). */
internal actual fun <R> (suspend R.() -> Unit).startOnThisThread(
    receiver: R,
    completion: Continuation<Unit>,
): Any? = startCoroutineUninterceptedOrReturn(receiver, completion)
