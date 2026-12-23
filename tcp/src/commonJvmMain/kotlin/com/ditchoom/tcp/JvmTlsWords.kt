package com.ditchoom.tcp

import com.ditchoom.transport.HeardAlert
import com.ditchoom.transport.PeerProof
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.TlsAlert
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TlsIoPhase
import com.ditchoom.transport.fault
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException

// Neither JSSE nor Conscrypt types the peer's alert: it is in the message, the JDK's by name, Conscrypt's by BoringSSL's error code.

/** What [e], thrown by an `SSLEngine` in [phase], comes to: by the peer's alert when its words name one, with what is known of the [peer], else by its class. */
internal fun tlsFault(
    e: SSLException,
    phase: TlsIoPhase,
    peer: PeerProof = PeerProof.None,
): TlsFault =
    heardAlert(e.message.orEmpty()).fault(phase, peer) {
        val said = engineWords(e)
        if (e is SSLHandshakeException) TlsFault.HandshakeFailed(said) else TlsFault.Platform(said)
    }

/** The alert of the peer that an engine's [message] names. An alert this side sent (the JDK puts its name first, in brackets) is not one. */
internal fun heardAlert(message: String): HeardAlert {
    jdkNamed.find(message)?.let { return HeardAlert.named(it.groupValues[1]) }
    // The JDK prints the alert's byte as a signed one: 200 is -56.
    jdkUnknown.find(message)?.let { return HeardAlert.numbered(it.groupValues[1].toInt() and BYTE_MASK) }
    if (message.contains(JDK_CLOSED, ignoreCase = true)) return HeardAlert.Told(TlsAlert.CloseNotify)
    if (message.contains(JDK_CANCELED, ignoreCase = true)) return HeardAlert.Told(TlsAlert(USER_CANCELED))
    for (error in libraryError.findAll(message)) {
        val code = error.groupValues[1].toLong(16)
        val reason = (code and REASON_MASK).toInt() - ALERT_REASONS
        if (code == CLOSED_IN_HANDSHAKE) return HeardAlert.Told(TlsAlert.CloseNotify)
        if ((code shr LIBRARY_SHIFT).toInt() in sslLibraries && reason in 0..MAX_ALERT) return HeardAlert.numbered(reason)
    }
    return HeardAlert.NotTold
}

/**
 * An engine's own words in [e], without what says nothing to a reader and differs from run to run and build to build: Conscrypt's
 * carries the address of its session and the path of the source file on the machine that compiled it.
 */
internal fun engineWords(e: SSLException): PlatformDetail {
    val message = e.message ?: return PlatformDetail.None
    val reasons = libraryError.findAll(message).map { it.groupValues[2] }.toList()
    if (reasons.isNotEmpty()) return PlatformDetail.Text("The TLS library failed: ${reasons.joinToString()}")
    return PlatformDetail.Text(message.replace(sessionAddress, ""))
}

// JDK builds differ in the case of these words.
private val jdkNamed = Regex("received (?:fatal alert|handshake warning): ([a-z0-9_]+)", RegexOption.IGNORE_CASE)
private val jdkUnknown = Regex("""Unknown alert description \((-?\d{1,3})\)""")
private const val JDK_CLOSED = "Received close_notify during handshake"
private const val JDK_CANCELED = "Received fatal close_notify alert"

/** One line of BoringSSL's error queue: `error:<code>:<library>:<function>:<REASON> (<file>:<line> ...)`. */
private val libraryError = Regex("error:([0-9a-fA-F]{8}):[^:\n]*:[^:\n]*:([^ \n]+)")
private val sessionAddress = Regex(" ?ssl=0x[0-9a-fA-F]+:?")

/** The SSL library's number in an error code: BoringSSL's, and OpenSSL's (an Android before Conscrypt's BoringSSL). */
private val sslLibraries = setOf(16, 20)

/** BoringSSL's `SSL_HANDSHAKE_FAILURE`: a read met the peer's close_notify before the handshake was done. Any alert has its own code. */
private const val CLOSED_IN_HANDSHAKE = 0x100000d7L
private const val LIBRARY_SHIFT = 24
private const val REASON_MASK = 0xfffL

/** An alert received is the reason 1000 plus its number, in both (`SSL_AD_REASON_OFFSET`). */
private const val ALERT_REASONS = 1000
private const val MAX_ALERT = 255
private const val USER_CANCELED = 90
private const val BYTE_MASK = 0xff
