package com.ditchoom.file

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

/** The answer of [case], run in a new process ([StrictCaseService]): OK (with what it measured, for the measuring cases), what was wrong, or that the process ended before it answered. */
internal fun inANewProcess(case: String): String {
        val answer = AtomicReference<String>()
        val answered = CountDownLatch(1)
        val gone = CountDownLatch(1)
        val connection =
            object : ServiceConnection {
                override fun onServiceConnected(
                    name: ComponentName,
                    service: IBinder,
                ) {
                    val replies =
                        Messenger(
                            Handler(Looper.getMainLooper()) { message ->
                                answer.set(message.data.getString("answer"))
                                answered.countDown()
                                true
                            },
                        )
                    Messenger(service).send(
                        Message.obtain().apply {
                            data = Bundle().apply { putString("case", case) }
                            replyTo = replies
                        },
                    )
                }

                override fun onServiceDisconnected(name: ComponentName) {
                    gone.countDown()
                }
            }
        assert(context.bindService(Intent(context, StrictCaseService::class.java), connection, Context.BIND_AUTO_CREATE))
        try {
            if (!answered.await(60, TimeUnit.SECONDS)) return "no answer in 60 s"
            // The service ends its process after the answer: the next case must not find it still there.
            gone.await(10, TimeUnit.SECONDS)
            return answer.get()
        } finally {
            context.unbindService(connection)
        }
    }
