package com.ditchoom.tcp

import java.net.InetAddress

/**
 * 127.0.0.1, by address. [InetAddress.getLoopbackAddress] is `::1` on Android (ART prefers IPv6), so a blocking peer bound
 * to it is not where a client connecting to "127.0.0.1" arrives; on the JDK it is 127.0.0.1 unless `java.net.preferIPv6Addresses` is set.
 */
internal fun loopbackV4(): InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
