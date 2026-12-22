package com.ditchoom.file

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi

/**
 * A view of `Dispatchers.IO` with a width of its own, which the program's other work there does not take from. A caller on `Dispatchers.Default`
 * shares its threads, so its call mostly runs on the thread it is on already. On a phone that is the difference: each thread woken costs 50 to
 * 250 us, and the read 4 (measured, `docs/perf-log.md`).
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal actual fun newSystemLane(): FileLane = FileLane(Dispatchers.IO.limitedParallelism(LANE_WIDTH), capacity = LANE_CAPACITY)
