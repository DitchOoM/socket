package com.ditchoom.tcp

import com.ditchoom.transport.InternalSocketApi

/** A server socket that completes a TLS handshake ([com.ditchoom.transport.TlsServerConfig]) with every connection it accepts. */
@InternalSocketApi
interface TlsTerminatingServer
