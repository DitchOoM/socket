@file:OptIn(RecordsRealBytes::class, com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * What the v4 file adds to the v3 one: a list of connections (protocol and address, so one file holds several protocols), the
 * time the recording began, the one general fact of any layer, and times as differences. A file of another version is named.
 */
class RecordingFileV4Tests {
    private val memory = FileTestMemory()
    private val http = Where.Session("http#1")
    private val mqtt = Where.Session("mqtt#1")
    private val uptime = 9_000_000_000_000L

    private val connections =
        Connections.of(
            RecordedConnection(http, "http1-client/1", Origin.At("api.shop.test:443")),
            RecordedConnection(mqtt, "mqtt5-client/1", Origin.Unknown),
        )

    private fun copyOfText(
        text: String,
        recorder: Recorder<out Replayable>,
    ): PlatformBuffer {
        val part = memory.allocate(text.length.bytes)
        part.writeText(text)
        part.resetForRead()
        recorder.add(Nanos(uptime + 700), LayerEvent(mqtt, CallParts("tcp/read", listOf(5L, 7L), listOf(byteSegmentsOfChunk(part)))))
        return part
    }

    /** Two protocols in one recorder, on a clock that has run a long time: an HTTP link, a layer event of the MQTT session, a close. */
    private fun twoProtocols(): Recorder<FromStart> {
        val recorder = Recorder(1.MiB, WhenFull.Stop)
        recorder.add(Nanos(uptime), LinkOpened(http, LinkNumber(1), Nanos(uptime), RungName("tls")))
        recorder.add(Nanos(uptime + 100), FlushBegan(http, LinkNumber(1), Nanos(uptime + 100)))
        recorder.add(Nanos(uptime + 250), OfflinePassBegan(mqtt, Nanos(0), 1, TakenPlaces.None))
        copyOfText("t/1=21", recorder)
        recorder.add(Nanos(uptime + 650), CloseAsked(http, kotlin.time.Duration.ZERO, com.ditchoom.outcome.EndCode.None))
        return recorder
    }

    private fun file(recorder: Recorder<out Replayable>): PlatformBuffer =
        recorder.recording().encode(memory, connections, Began.At(1_766_000_000_000L), RealBytesOnCi.Allow)

    private fun read(file: ReadBuffer): ReadBack = RecordingFile.read(file, memory)

    @Test
    fun twoProtocolsAndTheirAddressesAreInOneFileAndComeBack() {
        val recorder = twoProtocols()
        val file = file(recorder)
        val head = file.slice(0, 200).readText(200).lines()
        assertEquals("socket-recording v10 REAL-BYTES do not share", head[0])
        assertEquals("began 1766000000000", head[1])
        assertEquals("connections 2", head[2])
        assertEquals("connection http1-client/1 at api.shop.test:443", head[3])
        assertEquals("connection mqtt5-client/1 unknown", head[4])
        val back = assertIs<ReadBack.Replayable>(read(file))
        assertEquals(listOf("http1-client/1", "mqtt5-client/1"), back.connections.protocols())
        assertEquals(Origin.At("api.shop.test:443"), back.connections.of(http).origin)
        assertEquals(Origin.Unknown, back.connections.of(mqtt).origin)
        assertEquals(Began.At(1_766_000_000_000L), back.began)
        back.release()
        recorder.release()
        file.freeNativeMemory()
        memory.assertNoneLive()
    }

    @Test
    fun timesAreDifferences_theUptimeOfTheRecordingMachineIsNotInTheFile() {
        val recorder = twoProtocols()
        val file = file(recorder)
        val back = assertIs<ReadBack.Replayable>(read(file))
        val times =
            back.recorder
                .recording()
                .all
                .map { it.at.raw }
        assertEquals(listOf(0L, 100L, 250L, 700L, 650L).sorted().let { listOf(0L, 100L, 250L, 700L, 650L) }, times)
        val facts =
            back.recorder
                .recording()
                .all
                .map { it.fact }
        assertEquals(0L, (facts[0] as LinkOpened).now.raw, "a clock reading is read back as the fact's own time")
        assertEquals(100L, (facts[1] as FlushBegan).now.raw)
        assertEquals(0L, (facts[2] as OfflinePassBegan).now.raw, "no reading stays no reading")
        // No byte of the body holds the recorder's clock: the file is the same on any machine.
        val varint = ArrayList<Byte>()
        var x = uptime
        while (x != 0L) {
            varint += ((x and 0x7f).toInt() or (if (x ushr 7 != 0L) 0x80 else 0)).toByte()
            x = x ushr 7
        }
        val needle = varint.take(4)
        val found = (0..file.limit() - 4).any { i -> needle.indices.all { file[i + it] == needle[it] } }
        assertTrue(!found, "the recorder's clock is in the file")
        back.release()
        recorder.release()
        file.freeNativeMemory()
        memory.assertNoneLive()
    }

    @Test
    fun theGeneralFactKeepsItsLayerItsNumbersAndItsBytes() {
        val recorder = twoProtocols()
        val file = file(recorder)
        val back = assertIs<ReadBack.Replayable>(read(file))
        val event =
            back.recorder
                .recording()
                .all
                .map { it.fact }
                .filterIsInstance<LayerEvent>()
                .single()
        assertEquals("tcp/read", event.layer)
        assertEquals(2, event.call.numberCount)
        assertEquals(7L, event.call.number(1))
        assertEquals("t/1=21", event.call.textOf(0))
        assertEquals(mqtt, event.at)
        back.release()
        recorder.release()
        file.freeNativeMemory()
        memory.assertNoneLive()
    }

    @Test
    fun aV3FileIsRefusedByNameAndNeverReadAsV4() {
        val v3 = hand("socket-recording v3 REAL-BYTES do not share\nmachine echo/1\nfacts 0 bytes 0 sessions 0\ncut none\n---\n")
        val answer = assertIs<ReadBack.Unreadable>(read(v3))
        assertEquals("3", assertIs<ReadFailure.UnknownVersion>(answer.failure).found)
        assertEquals("UnknownVersion(3, reads v5 to v10)", "${answer.failure}")
        v3.freeNativeMemory()
        memory.assertNoneLive()
    }

    @Test
    fun aFactOfASessionNobodyListedIsRefusedByName() {
        val recorder = twoProtocols()
        val onlyHttp = Connections.of(RecordedConnection(http, "http1-client/1", Origin.Unknown))
        val failure =
            assertFailsWith<ConnectionMissing> { recorder.recording().encode(memory, onlyHttp, Began.Unknown, RealBytesOnCi.Allow) }
        assertEquals(mqtt, failure.session)
        assertFailsWith<ConnectionInvalid> { Connections.of(connections[0], connections[0]) }
        assertFailsWith<ConnectionInvalid> { Origin.At("two\nlines") }
        assertFailsWith<ConnectionInvalid> { Began.At(-1) }
        recorder.release()
        memory.assertNoneLive()
    }

    @Test
    fun everyCutIsRefused() {
        val recorder = twoProtocols()
        val file = file(recorder)
        for (length in 0 until file.limit()) {
            val shorter = copyOf(file, length = length) { _, b -> b }
            assertIs<ReadBack.Unreadable>(read(shorter), "a file of $length of ${file.limit()} bytes was read")
            shorter.freeNativeMemory()
        }
        recorder.release()
        file.freeNativeMemory()
        memory.assertNoneLive()
    }

    @Test
    fun everyChangedByteIsRefused() {
        val recorder = twoProtocols()
        val file = file(recorder)
        for (index in 0 until file.limit()) {
            for (xor in intArrayOf(0x01, 0x80, 0xff)) {
                val changed = copyOf(file) { i, b -> if (i == index) (b.toInt() xor xor).toByte() else b }
                assertIs<ReadBack.Unreadable>(read(changed), "byte $index changed by $xor and the file was read")
                changed.freeNativeMemory()
            }
        }
        recorder.release()
        file.freeNativeMemory()
        memory.assertNoneLive()
    }

    @Test
    fun aFuzzedFileWithAMendedChecksumIsReadOrRefusedAndGivesEverythingBack() {
        val recorder = twoProtocols()
        val file = file(recorder)
        val size = file.limit()
        val random = Random(20261220)
        var readable = 0
        var refused = 0
        repeat(6_000) {
            val flips = 1 + random.nextInt(3)
            val at = IntArray(flips) { random.nextInt(size - 12) }
            val value = IntArray(flips) { random.nextInt(256) }
            val mutated = copyOf(file, mend = true) { i, b -> at.indexOf(i).let { k -> if (k >= 0) value[k].toByte() else b } }
            when (val answer = read(mutated)) {
                is ReadBack.Replayable -> {
                    readable++
                    answer.release()
                }
                is ReadBack.ForReading -> Unit
                is ReadBack.Unreadable -> refused++
            }
            mutated.freeNativeMemory()
        }
        assertTrue(readable > 0 && refused > 0, "the fuzz reached both outcomes: $readable read, $refused refused")
        recorder.release()
        file.freeNativeMemory()
        memory.assertNoneLive()
    }

    @Test
    fun aHeaderThatLiesIsRefusedBeforeAnythingIsMade() {
        val body = byteArrayOf(0, 5, 0, 1, 's'.code.toByte(), 0)
        val lies =
            listOf(
                "began yesterday\nconnections 1\nconnection x/1 unknown\nfacts 1 bytes 0\ncut none\n---\n",
                "began unknown\nconnections 2\nconnection x/1 unknown\nconnection y/1 unknown\nfacts 1 bytes 0\ncut none\n---\n",
                "began unknown\nconnections 1\nconnection x/1 maybe\nfacts 1 bytes 0\ncut none\n---\n",
                "began unknown\nconnections 1\nconnection x/1 at \nfacts 1 bytes 0\ncut none\n---\n",
                "began unknown\nconnections 1\nconnection two words unknown\nfacts 1 bytes 0\ncut none\n---\n",
                "began unknown\nconnections 1\nfacts 1 bytes 0\ncut none\n---\n",
                "began -5\nconnections 1\nconnection x/1 unknown\nfacts 1 bytes 0\ncut none\n---\n",
                "began unknown\nconnections 0\nfacts 1 bytes 0\ncut none\n---\n",
            )
        for (head in lies) {
            val f = withBody(head, body)
            assertIs<ReadBack.Unreadable>(read(f), head)
            f.freeNativeMemory()
        }
        assertEquals(0, memory.live)
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────────────────────────

    private fun hand(head: String): PlatformBuffer = withBody(head, ByteArray(0))

    /** [head] as text, [body], and a right checksum and end mark. */
    private fun withBody(
        head: String,
        body: ByteArray,
    ): PlatformBuffer {
        val prefix = if (head.startsWith("socket-recording")) head else "socket-recording v5 REAL-BYTES do not share\n$head"
        val out = memory.allocate((prefix.length + body.size + 12).bytes)
        out.writeText(prefix)
        for (b in body) out.writeByte(b)
        var hash = RecordingWriter.FNV_BASIS
        for (i in 0 until out.position()) hash = RecordingWriter.fold(hash, out[i].toInt())
        for (i in 0 until 8) out.writeByte(((hash ushr (8 * i)) and 0xff).toByte())
        out.writeText("END\n")
        out.resetForRead()
        return out
    }

    private fun copyOf(
        from: ReadBuffer,
        length: Int = from.limit(),
        mend: Boolean = false,
        change: (Int, Byte) -> Byte,
    ): PlatformBuffer {
        val out = memory.allocate(maxOf(length, 1).bytes)
        for (i in 0 until length) out.writeByte(change(i, from[i]))
        if (mend && length > 12) {
            var hash = RecordingWriter.FNV_BASIS
            for (i in 0 until length - 12) hash = RecordingWriter.fold(hash, out[i].toInt())
            for (i in 0 until 8) out[length - 12 + i] = ((hash ushr (8 * i)) and 0xff).toByte()
        }
        out.resetForRead()
        return out
    }
}
