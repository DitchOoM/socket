package com.ditchoom.tcp

import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertIs

/**
 * [wrapJvmException] classifies a bare IOException by its message, and each OS words the same
 * errno differently. These pin the wordings CI has actually seen, so a host this suite does not
 * run on (Windows, from a Mac) still has its mapping checked on every JVM lane.
 */
class JvmExceptionMessageMappingTests {
    @Test
    fun aPosixResetIsConnectionReset() {
        assertIs<TransportFailure.Closed.ConnectionReset>(
            assertIs<TransportException>(wrapJvmException(IOException("Connection reset by peer"))).failure,
        )
    }

    @Test
    fun aWindowsResetIsConnectionResetNotAGenericClose() {
        // WSAECONNRESET (10054), from Windows JVM Tests on PR #797. Its "closed" used to map to General.
        assertIs<TransportFailure.Closed.ConnectionReset>(
            assertIs<TransportException>(
                wrapJvmException(IOException("An existing connection was forcibly closed by the remote host")),
            ).failure,
        )
    }

    @Test
    fun aWindowsLocalAbortIsConnectionResetNotAGenericIoError() {
        // WSAECONNABORTED (10053): Windows words a write on a connection its own stack aborted (the peer reset it first) this way.
        assertIs<TransportFailure.Closed.ConnectionReset>(
            assertIs<TransportException>(
                wrapJvmException(IOException("An established connection was aborted by the software in your host machine")),
            ).failure,
        )
    }

    @Test
    fun aBrokenPipeIsBrokenPipe() {
        assertIs<TransportFailure.Closed.BrokenPipe>(assertIs<TransportException>(wrapJvmException(IOException("Broken pipe"))).failure)
    }

    @Test
    fun aLocalCloseIsGeneral() {
        assertIs<ClosedFault>(assertIs<TransportException>(wrapJvmException(IOException("Socket closed"))).failure)
    }
}
