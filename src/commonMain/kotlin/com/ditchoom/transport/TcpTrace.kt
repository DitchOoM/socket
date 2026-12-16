@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport

import com.ditchoom.buffer.bytes
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.TraceFact
import com.ditchoom.sansio.TraceOf
import com.ditchoom.sansio.Traced
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.put
import com.ditchoom.sansio.traceOf

/** What the TCP layer's trace keeps ([Tcp.Everything]): the notable [SocketObserved] facts and the trace-only ones below. */
sealed interface TcpTraced : Traced

/** The layer of a TCP or TLS connection's facts: `TransportConfig.withTrace(Tcp.Everything, recorder)`. */
object Tcp {
    /** Every fact of every connection made with the config: its connect, its bytes each way, its half close, its end. */
    val Everything: TraceOf<TcpTraced> = traceOf()
}

/** [bytes] arrived on the link [at] and went to its session. Their content is never in a fact. */
@ConsistentCopyVisibility
data class Received internal constructor(
    override val at: Where.Link,
    val bytes: Long,
) : TraceFact(),
    TcpTraced {
    override fun write(out: FactWriter): Unit = out.put("bytes", bytes.bytes)
}

/** [bytes] were written to the link [at]; the write returned. */
@ConsistentCopyVisibility
data class Sent internal constructor(
    override val at: Where.Link,
    val bytes: Long,
) : TraceFact(),
    TcpTraced {
    override fun write(out: FactWriter): Unit = out.put("bytes", bytes.bytes)
}

/** Our direction of the link [at] ended (a FIN); reads go on. */
@ConsistentCopyVisibility
data class HalfClosed internal constructor(
    override val at: Where.Link,
) : TraceFact(),
    TcpTraced {
    override fun write(out: FactWriter) = Unit
}
