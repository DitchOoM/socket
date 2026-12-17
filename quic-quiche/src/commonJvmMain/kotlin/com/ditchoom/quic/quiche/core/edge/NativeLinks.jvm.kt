package com.ditchoom.quic.quiche.core.edge

/** A JVM's links ride the JDK stack's channels, never the native stack. */
internal actual fun nativeLinks(): NativeLinks = NativeLinks.Absent
