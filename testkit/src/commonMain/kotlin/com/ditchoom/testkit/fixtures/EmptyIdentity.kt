package com.ditchoom.testkit.fixtures

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.transport.tls.TlsIdentity

/** An identity with nothing in it, for a test whose engine never reads the one it is given. A server that reads it is refused. */
fun emptyIdentity(): TlsIdentity = TlsIdentity.pem(ReadBuffer.EMPTY_BUFFER, ReadBuffer.EMPTY_BUFFER)
