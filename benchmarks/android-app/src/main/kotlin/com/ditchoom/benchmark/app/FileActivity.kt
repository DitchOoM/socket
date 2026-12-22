package com.ditchoom.benchmark.app

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.WindowManager
import android.widget.TextView
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext

/**
 * What a small read and a small append cost an app through `:file`, beside `Dispatchers.IO`, the channel on the caller's thread and the
 * ways to make it cheaper ([FileWays]). Started by `file-compare.sh`, which compiles the app each way before:
 *
 *     am start -n com.ditchoom.benchmark.app/.FileActivity --es caller default --ei rounds 9 --ei ops 300 --ei pause 0
 *
 * `caller` is `default` (a coroutine on Dispatchers.Default) or `main` (the main thread); `pause` is the time between two operations in
 * ms, since an app that reads now and then finds its threads asleep and the CPU slow. The ways take turns, another one first each round.
 */
class FileActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val status = TextView(this).apply { text = "running" }
        setContentView(status)
        val caller: CoroutineDispatcher =
            if (intent.getStringExtra("caller") ==
                "main"
            ) {
                OnTheMainThread(Handler.createAsync(Looper.getMainLooper()))
            } else {
                Dispatchers.Default
            }
        val plan =
            Plan(
                rounds = intent.getIntExtra("rounds", 9),
                ops = intent.getIntExtra("ops", 300),
                pause = intent.getIntExtra("pause", 0).toLong(),
                only = intent.getStringExtra("only").orEmpty(),
            )
        val dir = File(filesDir, "file-bench").apply { mkdirs() }
        val shared = File(getExternalFilesDir(null), "file-bench").apply { mkdirs() }
        thread(name = "file-bench") {
            val result = runCatching { runBlocking { withContext(caller) { FileWays(dir, shared, plan).run { say(it) } } } }
            dir.deleteRecursively()
            shared.deleteRecursively()
            say(result.fold({ "END ok" }, { "END failed $it ${it.stackTrace.take(6)}" }))
            runOnUiThread { status.text = "done" }
        }
    }

    private fun say(line: String) {
        Log.i("FILEBENCH", line)
    }
}

internal class Plan(
    val rounds: Int,
    val ops: Int,
    val pause: Long,
    val only: String,
)

private class OnTheMainThread(
    private val handler: Handler,
) : CoroutineDispatcher() {
    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        handler.post(block)
    }
}
