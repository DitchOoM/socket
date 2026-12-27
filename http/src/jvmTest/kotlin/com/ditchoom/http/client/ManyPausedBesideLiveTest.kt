package com.ditchoom.http.client

import kotlin.test.Test

/** [PausedBesideLiveTest] with as many paused downloads as a connection has streams for: many bytes, so on the JVM alone. */
class ManyPausedBesideLiveTest {
    @Test
    fun fiftyPausedDownloadsStopNeitherALiveOneNorSmallCalls() = pausedBesideALiveOne(50)

    @Test
    fun ninetyEightPausedDownloadsStopNeitherALiveOneNorSmallCalls() = pausedBesideALiveOne(98)
}
