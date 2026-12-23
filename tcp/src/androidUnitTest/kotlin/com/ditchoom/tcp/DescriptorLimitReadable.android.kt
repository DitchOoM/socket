package com.ditchoom.tcp

/**
 * Not in a unit test: Android's sources read the limit from `/proc/self/limits` with StrictMode's leave, and the StrictMode of a unit test's
 * android.jar is a stub that throws. The device test reads it.
 */
internal actual fun descriptorLimitIsReadable(): Boolean = false
