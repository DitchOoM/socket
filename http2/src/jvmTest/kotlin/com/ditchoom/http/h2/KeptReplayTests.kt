package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.testshared.KeptReplay
import kotlin.test.Test

/** `./gradlew replayRecording -Pfile=<recording>` plays a kept recording of an HTTP/2 connection here; every other run skips it. */
class KeptReplayTests {
    @Test
    fun theKeptRecordingPlays() = KeptReplay.play { memory -> Http2Protocol(memory, heads = BufferFactory.managed()) }
}
