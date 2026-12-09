package android.os

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Stands in for the platform's class, which is a stub in unit tests: the main thread is [main]'s, so a test that runs
 * there takes the library's Android main thread paths, and every other test runs off it as before.
 */
class Looper private constructor(
    private val of: Thread,
) {
    fun getThread(): Thread = of

    companion object {
        val main: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "fake-android-main").apply { isDaemon = true } }

        private val looper: Looper by lazy { Looper(main.submit<Thread> { Thread.currentThread() }.get()) }

        @JvmStatic
        fun getMainLooper(): Looper = looper
    }
}
