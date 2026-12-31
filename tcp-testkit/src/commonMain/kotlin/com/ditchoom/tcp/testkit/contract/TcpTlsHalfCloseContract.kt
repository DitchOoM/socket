package com.ditchoom.tcp.testkit.contract

import com.ditchoom.buffer.writeText
import com.ditchoom.io.testkit.contract.ContractFactory
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.HalfCloseNotOnTheWire
import com.ditchoom.outcome.Handle
import com.ditchoom.tcp.TcpConnection
import kotlin.jvm.JvmInline
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * What an engine hands [TcpTlsHalfCloseContract] to run: a TLS client connected to an echo server, or why there is none here.
 */
sealed interface TlsHalfCloseRig {
    /**
     * A TLS [client] connected to a server that echoes what it reads and, once it read the client's end (close_notify), writes
     * [trailer] and closes. [halfClose] is what this platform's `closeWrite` does under TLS.
     */
    @Handle
    class Ready(
        val client: TcpConnection,
        val trailer: String,
        val halfClose: TlsHalfClose,
    ) : TlsHalfCloseRig

    /** This platform cannot run a TLS server (or the case) here; [why] names the reason for the log. The suite passes without running. */
    @JvmInline
    value class Unavailable(
        val why: String,
    ) : TlsHalfCloseRig
}

/**
 * Half-close under TLS (RFC 8446 section 6.1): a TLS client that ends its direction with `closeWrite` sends close_notify and then a
 * FIN, and keeps reading what the server writes after reading that end. Where the platform cannot put it on the wire
 * ([TlsHalfClose.NotOnTheWire], Network.framework), `closeWrite` answers [HalfCloseNotOnTheWire] and sent nothing: the case then asserts
 * exactly that, so the one platform where the half-close cannot hold is named, never silently skipped.
 *
 * An engine subclasses it once, with a factory of [TlsHalfCloseRig]s made by its own code.
 */
abstract class TcpTlsHalfCloseContract(
    private val rigs: ContractFactory<TlsHalfCloseRig>,
) {
    @Test
    fun aTlsClientThatEndsItsDirectionReadsWhatThePeerWritesAfterReadingThatEnd() =
        runTcpContract(rigs) {
            when (val rig = rigs.create()) {
                is TlsHalfCloseRig.Unavailable -> Unit
                is TlsHalfCloseRig.Ready -> {
                    rig.client.write { writeText("ping") }.mustSucceed()
                    when (rig.halfClose) {
                        TlsHalfClose.NotOnTheWire -> assertSame(HalfCloseNotOnTheWire, rig.client.closeWrite().failureOrFail())
                        TlsHalfClose.OnTheWire -> {
                            rig.client.closeWrite().mustSucceed()
                            // The server echoes, and writes its trailer only once it read our close_notify.
                            val read = rig.client.readToEnd()
                            assertEquals("ping${rig.trailer}", read.text)
                            assertSame(End.PeerFinished, read.end)
                        }
                    }
                }
            }
        }
}
