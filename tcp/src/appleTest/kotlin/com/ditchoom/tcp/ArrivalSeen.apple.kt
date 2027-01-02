package com.ditchoom.tcp

/** Network.framework shows no acknowledgement counter: a close over it says HandedOver, never Confirmed. */
internal actual val engineNeverSeesArrival: Boolean = true
