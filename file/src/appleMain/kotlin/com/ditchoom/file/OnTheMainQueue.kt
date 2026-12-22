package com.ditchoom.file

import kotlinx.coroutines.suspendCancellableCoroutine
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import kotlin.coroutines.resume

/**
 * What [read] answers on the main queue, where the system's own objects want to be asked. A program whose main queue does not run gets no answer,
 * and what is not known stays unknown.
 */
internal suspend fun <T> onTheMainQueue(read: () -> T): T =
    suspendCancellableCoroutine { cont -> dispatch_async(dispatch_get_main_queue()) { cont.resume(read()) } }
