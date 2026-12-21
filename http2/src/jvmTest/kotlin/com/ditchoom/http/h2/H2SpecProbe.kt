@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class, com.ditchoom.sansio.RecordsRealBytes::class, com.ditchoom.transport.InternalSocketApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.managed
import com.ditchoom.io.MonotonicClock
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.SentBytes
import com.ditchoom.sansio.WhenFull
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test

internal class H2SpecProbe {
    @Test
    fun probe() {
        val bin = System.getenv("H2SPEC_BIN")?.takeIf { it.isNotBlank() } ?: return
        val recorder = Recorder(64.MiB, WhenFull.Stop)
        val report = File("/private/tmp/claude-501/s/373225996888/scratchpad/h2fx-agent/cap/probe.xml")
        H2TestServer(replaying = Replaying.of(recorder, MonotonicClock, BufferFactory.managed(), SentBytes.Keep)).use { server ->
            val p = ProcessBuilder(bin, "-h", "127.0.0.1", "-p", server.port.toString(), "-o", "5", "-j", report.path)
                .redirectErrorStream(true).redirectOutput(File("/private/tmp/claude-501/s/373225996888/scratchpad/h2fx-agent/cap/probe.log")).start()
            p.waitFor(5, TimeUnit.MINUTES)
        }
        val all = recorder.recording().all
        val out = File("/private/tmp/claude-501/s/373225996888/scratchpad/h2fx-agent/cap/probe.facts")
        out.writeText(all.joinToString("\n") { "${it.at.raw} ${it.fact}" })
    }
}
