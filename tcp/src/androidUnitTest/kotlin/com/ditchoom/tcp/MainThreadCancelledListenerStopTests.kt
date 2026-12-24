@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import android.os.Looper
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.net.BindException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.Callable
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * A listener stopped by a caller that is already cancelled (a stop in its `finally`): the port is free when the stop
 * returned or raised. Off the main thread it is; on Android's main thread the hop around `aClose` is entered cancelled.
 */
class MainThreadCancelledListenerStopTests {
    private fun portIsFree(port: Int): Boolean =
        try {
            ServerSocket().use {
                it.reuseAddress = false
                it.bind(InetSocketAddress("127.0.0.1", port))
            }
            true
        } catch (_: BindException) {
            false
        }

    private fun stoppedByACancelledCaller(on: CoroutineDispatcher): Pair<Boolean, Boolean> =
        runBlocking {
            val listener = TcpListener.bindLoopback(0).orReturn { error("not bound: $it") }
            val port = listener.port.number
            var wentOn = false
            launch(on, start = CoroutineStart.DEFAULT) {
                cancel()
                try {
                    listener.stopAccepting()
                    wentOn = true
                } finally {
                    // nothing: what the stop did is looked at below
                }
            }.join()
            val free = portIsFree(port)
            if (!free) kotlinx.coroutines.withContext(Dispatchers.IO) { listener.stopAccepting() }
            free to wentOn
        }

    @Test
    fun offTheMainThreadACancelledCallersStopFreesThePort() {
        val (free, wentOn) = stoppedByACancelledCaller(Dispatchers.IO)
        assertTrue(free, "the port is still bound after a cancelled caller's stop off the main thread")
        assertTrue(wentOn, "the stop raised")
    }

    @Test
    fun onTheMainThreadACancelledCallersStopFreesThePort() {
        // Looked up here, off the main thread: the fake looper starts its thread from the first call, which must not be made on that thread.
        assertTrue(!onAndroidMainThread())
        assertTrue(Looper.main.submit(Callable { onAndroidMainThread() }).get(), "the main thread is not faked")
        val (free, wentOn) = stoppedByACancelledCaller(Looper.main.asCoroutineDispatcher())
        assertTrue(free, "the port is still bound after a cancelled caller's stop on the main thread (stop returned: $wentOn)")
        assertTrue(wentOn, "the stop raised")
    }
}
