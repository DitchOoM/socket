package com.ditchoom.io

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

/**
 * Whether the calling thread is the Android main thread (never on a desktop JVM). Each platform answers for itself (`Looper.getMainLooper()` on Android, none
 * on a desktop JVM): this source set is shared by both.
 */
@InternalIoApi
expect fun onAndroidMainThread(): Boolean

/**
 * Runs [block] on [Dispatchers.IO] when called on the Android main thread, and in place otherwise.
 *
 * Android treats every socket system call on the main thread as a violation, blocking or not: the
 * default thread policy of an app's main thread turns one into a `NetworkOnMainThreadException`. A
 * connect, read or write that would merely start (or try) a non-blocking operation on any other
 * thread therefore has to move when the caller is the main thread. Anywhere else — every desktop JVM
 * thread, and every Android thread but the main one — the check is one reference comparison and the
 * call stays where it is, with no dispatch (the QUIC datapath sends from its own threads, never the main one).
 *
 * A caller cancelled just as [block] finishes on [Dispatchers.IO] never receives its result
 * (`withContext` discards it), so that result is handed to [onAbandoned] — which closes or frees
 * whatever the caller would otherwise have owned.
 */
@InternalIoApi
suspend inline fun <T> offTheAndroidMainThread(
    crossinline onAbandoned: (T) -> Unit = {},
    crossinline block: suspend () -> T,
): T {
    if (!onAndroidMainThread()) return block()
    var produced: Result<T>? = null
    try {
        return withContext(Dispatchers.IO) { block().also { produced = Result.success(it) } }
    } catch (e: CancellationException) {
        produced?.getOrNull()?.let { onAbandoned(it) }
        throw e
    }
}
