package com.ditchoom.tcp

import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.SSLProtocolException
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.ProtocolNegotiation

/** The answer to this config's offer when the server picked none. */
@InternalSocketApi
fun TlsConfig.noneAgreed(): ProtocolNegotiation =
    if (applicationProtocols.isEmpty()) ProtocolNegotiation.NotOffered else ProtocolNegotiation.NotNegotiated

/**
 * The answer to this config's offer when the server picked [picked], a name in the form [naming] gives an offered
 * protocol; a name that was not offered fails the handshake.
 */
@InternalSocketApi
fun TlsConfig.agreedOn(
    picked: String,
    naming: (ApplicationProtocol) -> String = ApplicationProtocol::name,
): ProtocolNegotiation.Agreed =
    applicationProtocols.firstOrNull { naming(it) == picked }?.let { ProtocolNegotiation.Agreed(it) }
        ?: throw SSLProtocolException(TlsFault.ApplicationProtocolNotOffered(applicationProtocols.toString()))
