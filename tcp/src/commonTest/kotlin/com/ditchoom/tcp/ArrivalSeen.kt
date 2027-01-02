package com.ditchoom.tcp

/**
 * Whether this platform's engine can never see the bytes of a close arrive (no acknowledgement counter: JVM, Android, Node). Linux and Apple can,
 * unless their counter can no longer be read, so they are the ones whose close may say either leaf.
 */
internal expect val engineNeverSeesArrival: Boolean
