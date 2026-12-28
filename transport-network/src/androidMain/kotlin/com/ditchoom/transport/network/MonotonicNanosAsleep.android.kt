package com.ditchoom.transport.network

import android.os.SystemClock

internal actual fun sleeplessNanos(): Long = SystemClock.elapsedRealtimeNanos()
