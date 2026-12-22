package com.ditchoom.quic.quiche.core.observe

import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.put
import kotlin.time.Duration

/**
 * Reading the socket of the server [at] failed [failures] times in a row with an error of the system that has no name here: it is read
 * again after [pause]. Told once for each length the pause grows to. The server goes on: its connections, and what it sends, are not paused.
 */
internal class ServerReceivePaused(
    override val at: Where.Server,
    val pause: Duration,
    val failures: Int,
) : Fact() {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter) {
        out.put("pause", Shown(pause.toString()))
        out.put("failures", Shown(failures.toString()))
    }
}
