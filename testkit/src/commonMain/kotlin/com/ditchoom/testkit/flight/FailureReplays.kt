@file:OptIn(ExperimentalSansIoApi::class, RecordsRealBytes::class, InternalSocketApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.testkit.flight

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.managed
import com.ditchoom.sansio.Began
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FromStart
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.encode
import com.ditchoom.tcp.RecordingNetwork
import com.ditchoom.tcp.SocketNetwork
import com.ditchoom.transport.InternalSocketApi
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The replay file of a failed test that ran on a testkit network, with no opt-in by the test. A network of the testkit ([com.ditchoom.testkit.net.FakeNetwork])
 * made while a test is being kept ([TestFlights.begin], or a recorded body) is made over a [RecordingNetwork] of its own, so every
 * connection the test dialled and every one its servers accepted is told to a recording. When the test fails the recording is written
 * beside the rest of its bundle as `<method>.network.replay.recording` (`<method>.network2.replay.recording` for a second network);
 * a test that passes drops it. A test that made no testkit network has no recording, and nothing is made for it: with nothing kept
 * ([active] false: no runner began the test) a network is not wrapped, so there is no wrapper, no tap and no copy.
 *
 * The file holds real bytes of the test's own traffic (a test's loopback, never a user's), so it is written on a CI machine too
 * ([RealBytesOnCi.Allow]): it goes to the lane's failure artifact, never into the repository.
 */
internal object FailureReplays {
    private class Held(
        val network: RecordingNetwork,
        val recorder: Recorder<FromStart>,
    )

    private val active = AtomicBoolean(false)
    private val held = AtomicReference<List<Held>>(emptyList())

    /** A test begins being kept: networks made from now on record. What an earlier test left is given back. */
    fun begin() {
        release()
        active.store(true)
    }

    /** The test passed or was dropped: nothing is kept for it. */
    fun end() {
        active.store(false)
        release()
    }

    /** [core] as the testkit's network hands out its sockets: through a recording while a test is kept, else [core] itself. */
    fun wrap(core: SocketNetwork): SocketNetwork {
        if (!active.load()) return core
        val recorder = Recorder<FromStart>(BUDGET.MiB, WhenFull.Stop)
        val network = RecordingNetwork.over(core, recorder)
        val entry = Held(network, recorder)
        while (true) {
            val was = held.load()
            if (held.compareAndSet(was, was + entry)) break
        }
        return network
    }

    /** The replay file each network made so far would be written as, in memory (the caller frees them): what a test of the recording reads. */
    internal fun encodedNow(): List<com.ditchoom.buffer.PlatformBuffer> =
        held.load().map { entry ->
            entry.recorder.recording().encode(BufferFactory.managed(), entry.network.connections(), Began.Unknown, RealBytesOnCi.Allow)
        }

    /** How many testkit networks this test made so far: what a replay file is written for. */
    fun networks(): Int = held.load().size

    /**
     * Writes the replay file of every network the failed [test] made, and gives the recordings back: the files are named in the bundle,
     * and a second call (the runner's, after a recorded body's own) finds nothing left to write.
     */
    fun save(test: TestName): List<WrittenFile> {
        try {
            return write(test)
        } finally {
            end()
        }
    }

    private fun write(test: TestName): List<WrittenFile> {
        val files = ArrayList<WrittenFile>()
        val all = held.load()
        for ((n, entry) in all.withIndex()) {
            if (entry.recorder
                    .recording()
                    .all
                    .isEmpty()
            ) {
                continue
            }
            val directory = flightDirectory() + "/" + test.testClass
            val path = "$directory/${test.method}.network${if (n == 0) "" else (n + 1).toString()}.replay.recording"
            val file =
                try {
                    entry.recorder.recording().encode(
                        BufferFactory.managed(),
                        entry.network.connections(),
                        Began.Unknown,
                        RealBytesOnCi.Allow,
                    )
                } catch (e: Throwable) {
                    continue // a recording that cannot be written is no reason to lose the rest of the bundle
                }
            try {
                if (makeDirectories(directory) && writeBytesFile(path, file)) files += WrittenFile.Replay(path)
            } finally {
                file.freeNativeMemory()
            }
        }
        return files
    }

    private fun release() {
        val was = held.exchange(emptyList())
        for (entry in was) entry.recorder.release()
    }

    private const val BUDGET = 4
}
