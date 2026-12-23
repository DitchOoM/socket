@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.transport.HeardAlert
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TlsAlert
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TlsIoPhase
import com.ditchoom.transport.fault
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** The alert of a peer meets a connection in the operation that was going on: a write's alert is a write's, not a read's. */
class TlsMomentPhaseTests {
    @Test
    fun anAlertOfAnOpenConnectionKeepsThePhaseOfTheOperationThatMetIt() {
        for (phase in listOf(TlsIoPhase.Read, TlsIoPhase.Write, TlsIoPhase.Shutdown)) {
            val fault = HeardAlert.Told(TlsAlert(42)).fault(phase) { TlsFault.IoFailed(phase, PlatformDetail.None) }
            assertEquals(phase, assertIs<TlsFault.RefusedByPeer>(fault).phase, "$phase")
        }
    }

    @Test
    fun anAlertOfTheHandshakeIsTheHandshakes() {
        val fault = HeardAlert.Told(TlsAlert(42)).fault(TlsIoPhase.Handshake) { TlsFault.IoFailed(TlsIoPhase.Read, PlatformDetail.None) }
        assertEquals(TlsIoPhase.Handshake, assertIs<TlsFault.RefusedByPeer>(fault).phase)
    }

    /** Whatever makes a connection is its handshake: an accept's alert, too, came before the peer was known. */
    @Test
    fun eachCallsPhase() {
        val phases =
            SocketOperation.entries.associateWith { WhileDialing.Not(it).tlsPhase }.filterValues { it != TlsIoPhase.Handshake }
        assertEquals(
            mapOf(
                SocketOperation.Read to TlsIoPhase.Read,
                SocketOperation.Write to TlsIoPhase.Write,
                SocketOperation.Shutdown to TlsIoPhase.Shutdown,
            ),
            phases,
        )
    }

    @Test
    fun noAlertToldIsWhatTheEngineSaidOtherwise() {
        val fault = HeardAlert.NotTold.fault(TlsIoPhase.Write) { TlsFault.IoFailed(TlsIoPhase.Write, PlatformDetail.None) }
        assertEquals(TlsIoPhase.Write, assertIs<TlsFault.IoFailed>(fault).phase)
    }
}
