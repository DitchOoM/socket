package com.ditchoom.quic.quiche.core.time

/** The JVM reads no clock that counts a sleep, and no desktop claims a radio, which is what this one is for. */
internal actual fun sleeplessNanos(): Long = System.nanoTime()
