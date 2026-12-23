package com.ditchoom.tcp

import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TlsIoPhase

// The table of alerts, their numbers and what each says about trying again is common to every transport (com.ditchoom.transport.TlsAlert):
// QUIC and TCP say the same of the same alert. What stays here is the moment a call of TCP met it.

/** When a TLS failure that answers this call came: whatever makes a connection, a dial or an accept, is its handshake. */
internal val WhileDialing.tlsPhase: TlsIoPhase
    get() =
        when (site) {
            SocketOperation.Read -> TlsIoPhase.Read
            SocketOperation.Write -> TlsIoPhase.Write
            SocketOperation.Shutdown -> TlsIoPhase.Shutdown
            SocketOperation.Connect, SocketOperation.Accept, SocketOperation.Listen, SocketOperation.Open -> TlsIoPhase.Handshake
        }
