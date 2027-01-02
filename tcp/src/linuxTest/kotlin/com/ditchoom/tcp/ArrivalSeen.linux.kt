package com.ditchoom.tcp

/** The kernel's own unacknowledged-byte count (SIOCOUTQ) is read: a close that lost nothing may say Confirmed. */
internal actual val engineNeverSeesArrival: Boolean = false
