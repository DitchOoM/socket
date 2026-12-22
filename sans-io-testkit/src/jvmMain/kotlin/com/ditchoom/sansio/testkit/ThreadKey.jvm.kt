package com.ditchoom.sansio.testkit

internal actual fun currentThreadKey(): Long = Thread.currentThread().id
