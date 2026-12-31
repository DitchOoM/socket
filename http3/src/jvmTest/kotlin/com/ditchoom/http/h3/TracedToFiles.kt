package com.ditchoom.http.h3

import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.trace.QlogDeclaration
import com.ditchoom.quic.trace.QuicConnectionCapture
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.trace.TraceSink
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** [QuicServerOptions.Default] recording each accepted connection onto its own `server-NNNN.trace` file in [directory]. */
internal fun tracedTo(directory: File): QuicServerOptions {
    val sequence = AtomicInteger()
    val capture =
        QuicTraceCapture.minting({
            val out = directory.resolve("server-${sequence.incrementAndGet().toString().padStart(4, '0')}.trace").bufferedWriter()
            // One event at a time, in recording order (QuicTraceCapture.captureFor). Flushed per line: the file must be whole
            // when the lane stops this process, and a connection's few hundred lines cost nothing.
            QuicConnectionCapture(
                TraceSink { event ->
                    out.write(event.toString())
                    out.newLine()
                    out.flush()
                },
            )
        }, QlogDeclaration.NotBudgeted)
    return QuicServerOptions.Default.withTrace(Tracing.Captured(capture))
}
