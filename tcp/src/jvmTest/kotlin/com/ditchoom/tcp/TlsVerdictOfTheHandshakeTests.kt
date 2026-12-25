@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.buffer.writeBytes
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.tls.Tls
import com.ditchoom.transport.tls.TlsResumption
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.security.cert.Certificate
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** What our side makes of a handshake its engine calls done, and what it says when the engine refuses a record after it. In memory. */
class TlsVerdictOfTheHandshakeTests {
    /** [engine] with what its session says replaced by [says]. */
    private class SaysOfItsSession(
        private val engine: SSLEngine,
        private val says: (SSLSession) -> SSLSession,
    ) : NoRepeatEngine(engine) {
        override fun getSession(): SSLSession = says(engine.session)
    }

    /**
     * Whether a session was resumed is what the server's flight says. The age its engine gives the session has no part in it: the session of
     * a full handshake is told as new whether the engine calls it old or made this very millisecond.
     */
    @Test
    fun theAgeOfASessionSaysNothingOfWhetherItWasResumed() {
        for (age in listOf<(SSLSession) -> Long>({ 1_001L }, { it.creationTime }, { 0L }, { Long.MAX_VALUE })) {
            val pair =
                InMemoryTlsPair(
                    engineFor = {
                        SaysOfItsSession(it) { real ->
                            object : SSLSession by real {
                                override fun getCreationTime(): Long = age(real)
                            }
                        }
                    },
                )
            runBlocking { withTimeout(20.seconds) { pair.handshake() } }
            assertEquals(TlsResumption.Full, assertIs<Tls.Negotiated>(pair.client.settled).resumption)
        }
    }

    /** RFC 5246 section 7.4.2 and RFC 8446 section 4.4.2: a server presents a certificate. An engine that says it saw none is no reason to go on. */
    @Test
    fun aHandshakeWithoutAServerCertificateIsRefused() {
        val pair =
            InMemoryTlsPair(
                engineFor = {
                    SaysOfItsSession(it) { real ->
                        object : SSLSession by real {
                            override fun getPeerCertificates(): Array<Certificate> =
                                throw SSLPeerUnverifiedException("peer not authenticated")
                        }
                    }
                },
            )
        val thrown = runBlocking { withTimeout(20.seconds) { runCatching { pair.handshake() }.exceptionOrNull() } }
        assertEquals<TransportFailure>(
            TransportFailure.Tls.ServerCertificateRejected(PeerCertificateRejection.NoPeerCertificate),
            assertIs<TransportException>(thrown).failure,
        )
        assertEquals(Tls.None, pair.client.settled)
    }

    /**
     * A record the engine refuses: the read fails without waiting for the socket, and the alert that says why leaves after the write that
     * was already under way, whole. The peer opens that write, then reads the alert.
     */
    @Test
    fun theAlertOfARefusedRecordLeavesBehindTheWriteUnderWay() =
        runBlocking {
            withTimeout(20.seconds) {
                val pair = InMemoryTlsPair()
                pair.handshake()
                val released = pair.stallNextWrite()
                val writing = launch(start = CoroutineStart.UNDISPATCHED) { pair.client.wrap(plain("last words"), Duration.INFINITE) }
                pair.writeStalled.await()
                pair.deliver(pair.serverRecord("x").also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() })
                val read = pair.clientReads()
                assertEquals("failed", read.substringBefore(':'), read)
                released.complete(Unit)
                writing.join()
                assertEquals(ServerSaw.Data("last words"), pair.serverReads(untilBytes = 10))
                val alert = assertIs<ServerSaw.Failed>(pair.serverReads(untilBytes = 1)).failure
                assertEquals(true, "bad_record_mac" in alert, alert)
            }
        }

    /** The same with a close right behind the failed read: whichever of the two gets there first, the alert goes once and nothing follows it. */
    @Test
    fun aCloseRightBehindARefusedRecordStillSaysWhy() =
        runBlocking {
            withTimeout(20.seconds) {
                val pair = InMemoryTlsPair()
                pair.handshake()
                pair.deliver(pair.serverRecord("x").also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() })
                pair.clientReads()
                pair.client.closeOutbound()
                pair.client.sayGoodbye()
                val alert = assertIs<ServerSaw.Failed>(pair.serverReads(untilBytes = 1)).failure
                assertEquals(true, "bad_record_mac" in alert, alert)
                assertEquals(0, pair.leftOnTheWire())
            }
        }

    private fun plain(text: String): BaseJvmBuffer {
        val bytes = text.encodeToByteArray()
        val buffer = BufferFactory.Default.allocate(bytes.size.bytes)
        buffer.writeBytes(bytes)
        buffer.resetForRead()
        return buffer.unwrapFully() as BaseJvmBuffer
    }
}
