package com.ditchoom.io.loop

import android.os.Build

/** Android has `Selector.select(Consumer)` from API 33; below that the loops scan the key set. */
internal actual fun hasConsumerSelect(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
