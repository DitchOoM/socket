package com.ditchoom.udp

import java.io.IOException
import java.net.SocketException
import java.nio.channels.UnsupportedAddressTypeException

/**
 * Runs [call]. The JDK refuses an address of a family this host or this channel does not have with an exception that is no [IOException]:
 * [UnsupportedOperationException] from an open (a host without IPv6, `java.net.preferIPv4Stack`) and [UnsupportedAddressTypeException] from
 * a bind, a connect or a send. It is the system's EAFNOSUPPORT, and is thrown on as the JDK throws that one.
 */
internal inline fun <T> familyRefusalsAsIo(call: () -> T): T =
    try {
        call()
    } catch (refused: UnsupportedAddressTypeException) {
        throw familyNotSupported(refused)
    } catch (refused: UnsupportedOperationException) {
        throw familyNotSupported(refused)
    }

internal fun familyNotSupported(refused: RuntimeException): IOException =
    SocketException("Address family not supported").apply { initCause(refused) }
