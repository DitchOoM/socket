package com.ditchoom.io

internal actual fun systemEpochMillis(): Long =
    kotlin.time.Clock.System
        .now()
        .toEpochMilliseconds()
