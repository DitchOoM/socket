package com.ditchoom.quic.quiche.trace

import kotlinx.coroutines.launch
import platform.Foundation.NSNotificationCenter

/**
 * iOS says that an app went to the background and stops its threads some seconds later. The main thread, which hears it, waits for nothing:
 * the work runs beside it in the time left. The notification goes by its name, as this library links no UIKit; macOS never sends it.
 */
internal actual fun beforeTheAppIsStopped(handOn: suspend () -> Unit) {
    NSNotificationCenter.defaultCenter.addObserverForName(WENT_TO_BACKGROUND, `object` = null, queue = null) {
        recordingEnds.launch { handOn() }
    }
}

private const val WENT_TO_BACKGROUND = "UIApplicationDidEnterBackgroundNotification"
