package com.ditchoom.http.h1

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.testshared.KeptReplay
import kotlin.test.Test

/** `./gradlew replayRecording -Pfile=<recording>` plays a kept recording of an HTTP/1 connection here; every other run skips it. */
class KeptReplayTests {
    @Test
    fun theKeptRecordingPlays() = KeptReplay.play { memory -> Http1Protocol(memory, heads = BufferFactory.managed()) }
}
