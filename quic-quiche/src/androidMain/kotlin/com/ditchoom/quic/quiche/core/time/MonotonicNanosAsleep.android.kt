package com.ditchoom.quic.quiche.core.time

import android.os.SystemClock

internal actual fun sleeplessNanos(): Long = SystemClock.elapsedRealtimeNanos()
