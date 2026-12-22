package com.ditchoom.sansio.testkit

/** A number naming the thread running now: equal on one thread, different between two. A platform with one thread answers 0. */
internal expect fun currentThreadKey(): Long
