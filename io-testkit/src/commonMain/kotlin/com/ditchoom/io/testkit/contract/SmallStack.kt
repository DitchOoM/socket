package com.ditchoom.io.testkit.contract

import kotlinx.coroutines.CoroutineScope

/**
 * Runs [body] on one thread with a stack as small as the platform gives one (256 KiB asked for on the JVM and Android; the 512 KiB of a
 * second thread on Apple; the runtime's own elsewhere): code whose depth grows with what is queued ends there, and not only on a watch.
 */
internal expect suspend fun <T> onSmallStack(body: suspend CoroutineScope.() -> T): T
