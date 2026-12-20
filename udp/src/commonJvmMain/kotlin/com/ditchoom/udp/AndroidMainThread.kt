package com.ditchoom.udp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

/**
 * The Android main thread, or null on a desktop JVM. Looked up once, by reflection, because this
 * source set is shared with the desktop JVM, which has no `android.os.Looper`.
 */
internal val androidMainThread: Thread? =
    runCatching {
        val looperClass = Class.forName("android.os.Looper")
        val mainLooper = looperClass.getMethod("getMainLooper").invoke(null)
        looperClass.getMethod("getThread").invoke(mainLooper) as Thread
    }.getOrNull()

/**
 * Runs [block], a non-blocking socket call that never waits, on the calling thread even when that is the Android main thread:
 * there it runs with StrictMode's network check lifted ([withNetworkPermitted]) and the app's thread policy put back after it. On
 * every other thread (all of a desktop JVM's, all but the main one on Android) it is one reference comparison and [block] itself.
 *
 * Only for a call that is one non-blocking system call (a `sendto`, a `setsockopt`). A connect, a name lookup or any wait
 * stays behind [offTheAndroidMainThread].
 */
internal inline fun <T> permittingNetworkOnAndroidMain(block: () -> T): T =
    if (androidMainThread == null || Thread.currentThread() !== androidMainThread) block() else withNetworkPermitted(block)

/**
 * Runs [block] with the calling thread's StrictMode network detection off, and the thread's policy exactly as it was after.
 * Android-only (a desktop JVM has no policy: it just runs [block]); declared here so this source set holds no Android reference.
 */
internal expect inline fun <T> withNetworkPermitted(block: () -> T): T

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
 *
 * The same helper as the root module's; this module does not depend on it.
 */
internal suspend inline fun <T> offTheAndroidMainThread(
    crossinline onAbandoned: (T) -> Unit = {},
    crossinline block: suspend () -> T,
): T {
    if (androidMainThread == null || Thread.currentThread() !== androidMainThread) return block()
    var produced: Result<T>? = null
    try {
        return withContext(Dispatchers.IO) { block().also { produced = Result.success(it) } }
    } catch (e: CancellationException) {
        produced?.getOrNull()?.let { onAbandoned(it) }
        throw e
    }
}
