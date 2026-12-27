package com.ditchoom.http.client

import com.ditchoom.http.h2.H2Settings
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

/** [HeldDownloadsTest] with the windows and the link an app gets: 99 MiB held, so on the JVM alone. */
class HeldDownloadsAtTheDefaultsTest {
    @Test
    fun ninetyNinePausedDownloadsStopNoOtherCall() = runTest { HeldDownloads(this, H2Settings.Default).pausedOnesStopNobody(99) }
}
