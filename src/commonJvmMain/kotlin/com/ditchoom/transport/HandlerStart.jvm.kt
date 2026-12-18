package com.ditchoom.transport

import kotlin.coroutines.Continuation

/**
 * The JVM's calling convention, used directly: a suspend function type is a `Function2` whose last argument is the continuation.
 * The standard library's `startCoroutineUninterceptedOrReturn` wraps a function that is not a lambda (a reference, as here) in a
 * fresh continuation for every start (`wrapWithContinuationImpl`, 24 B a frame measured); this calls it with [completion] as it is.
 */
@Suppress("UNCHECKED_CAST")
internal actual fun <R> (suspend R.() -> Unit).startOnThisThread(
    receiver: R,
    completion: Continuation<Unit>,
): Any? = (this as Function2<R, Continuation<Unit>, Any?>).invoke(receiver, completion)
