package com.ditchoom.transport

import android.net.ConnectivityManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ditchoom.address.Host
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/** A main thread that waits for a lookup gets its answer: nothing the lookup needs runs on the main thread's queue. */
@RunWith(AndroidJUnit4::class)
class AndroidMainThreadLookupTests {
    private fun answerOnABlockedMainThread(text: String): Resolution? {
        var answer: Resolution? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            // The bound only turns a lookup that cannot end into a failure. It is longer than the system's own retries.
            answer = runBlocking { withTimeoutOrNull(60.seconds) { HostResolver.platform().resolve(Host(text) as Host.Name) } }
        }
        return answer
    }

    @Test
    fun aBlockedMainThreadIsAnswered() {
        assertNotNull("the lookup waited for the main thread, which waited for it", answerOnABlockedMainThread("missing.invalid"))
    }

    /** What the system says of a name that does not exist, fresh and then from its own cache: no address, and not why. */
    @Test
    fun aNameThatDoesNotExistIsUnexplainedTwice() {
        val name = Host("missing-too.invalid") as Host.Name
        val first = answerOnABlockedMainThread(name.ascii)
        val again = answerOnABlockedMainThread(name.ascii)
        assertEquals(first, again)
        val context = InstrumentationRegistry.getInstrumentation().context
        val expected =
            when (context.getSystemService(ConnectivityManager::class.java).activeNetwork) {
                null -> ResolveFailure.NoNetwork
                else -> ResolveFailure.Unexplained
            }
        assertEquals(Resolution.Failed(name, expected), first)
    }
}
