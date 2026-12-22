package com.ditchoom.tcp

import android.os.Looper

/**
 * The main looper's thread. Null where there is no Looper to ask: a plain JVM unit test of Android code runs against the stub
 * android.jar, whose `Looper.getMainLooper()` throws.
 */
internal actual val androidMainThread: Thread? = runCatching { Looper.getMainLooper()?.thread }.getOrNull()
