package com.ditchoom.http.h3

import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlin.time.Duration

/** A clock that stands still until a test moves it: whoever sleeps on it wakes when it is moved past their time, and never before. */
@OptIn(ExperimentalSansIoApi::class)
internal class HeldClock : Clock {
    private val at = MutableStateFlow(START)

    override fun now(): Nanos = Nanos(at.value)

    override suspend fun sleepUntil(time: Nanos) {
        at.first { it >= time.raw }
    }

    fun advance(by: Duration) {
        at.value += by.inWholeNanoseconds
    }

    private companion object {
        const val START = 1_000_000_000L
    }
}
