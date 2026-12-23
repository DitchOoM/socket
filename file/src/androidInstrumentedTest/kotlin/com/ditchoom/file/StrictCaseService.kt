package com.ditchoom.file

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.StrictMode
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files

/**
 * Runs one case of [AndroidMainThreadTests] on this process's main thread, with StrictMode watching its disk access, and ends the process after
 * the answer: the next case gets a new one. The answer is OK, or what was wrong.
 */
class StrictCaseService : Service() {
    private val main = Handler(Looper.getMainLooper())

    private val messenger =
        Messenger(
            Handler(Looper.getMainLooper()) { message ->
                val to = message.replyTo
                StrictCases.run(this, message.data.getString("case").orEmpty(), main) { answer ->
                    to.send(Message.obtain().apply { data = Bundle().apply { putString("answer", answer) } })
                }
                true
            },
        )

    override fun onBind(intent: Intent?): IBinder = messenger.binder
}

/** What each case does and what it expects; [run] reports through [reply] once StrictMode has told what it saw. */
internal object StrictCases {
    const val MISS = "miss on a sparse file"
    const val END = "end of a file of whole pages"
    const val FIRST = "first read of a process"
    const val CLOSE = "close racing reads"
    const val NEW_WITHOUT_DESCRIPTORS = "new file with no descriptor to finish opening"

    // Measuring cases (AndroidMeasureTests): they answer with what they measured.
    const val FIRST_CALLS = "first calls of a process"
    const val HIT_64K = "64 KiB in memory, paced"
    const val MISS_64K = "64 KiB not in memory, paced"

    fun run(
        service: Service,
        case: String,
        main: Handler,
        reply: (String) -> Unit,
    ) {
        val dir = Files.createTempDirectory(service.filesDir.toPath(), "strict").toFile()
        val seen = ArrayList<String>()
        val policy =
            StrictMode.ThreadPolicy
                .Builder()
                .detectDiskReads()
                .detectDiskWrites()
                .penaltyListener({ it.run() }, { told ->
                    if (told.stackTrace.any { it.className.startsWith("com.ditchoom.") }) {
                        seen += told.stackTrace.take(14).joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}" }
                    }
                })
                .build()
        val before = StrictMode.getThreadPolicy()
        var failed: String? = null
        var measured = ""
        try {
            failed =
                when (case) {
                    MISS -> {
                        val file = File(dir, "sparse").also { RandomAccessFile(it, "rw").use { f -> f.setLength(1L shl 20) } }
                        StrictCaseBodies.warm(dir)
                        StrictMode.setThreadPolicy(policy)
                        StrictCaseBodies.readAt(file, 1L shl 19)
                    }
                    END -> {
                        val file = File(dir, "pages").also { it.writeBytes(ByteArray(8192)) }
                        StrictCaseBodies.warm(dir)
                        StrictMode.setThreadPolicy(policy)
                        StrictCaseBodies.readAtTheEnd(file, 8192)
                    }
                    FIRST -> {
                        val file = File(dir, "first").also { it.writeText("0123456789") }
                        StrictMode.setThreadPolicy(policy)
                        StrictCaseBodies.readAt(file, 0)
                    }
                    CLOSE -> {
                        val file = File(dir, "closing").also { it.writeBytes(ByteArray(1 shl 16)) }
                        StrictCaseBodies.warm(dir)
                        StrictMode.setThreadPolicy(policy)
                        StrictCaseBodies.closeWhileReading(file)
                    }
                    NEW_WITHOUT_DESCRIPTORS -> StrictCaseBodies.newFileWithNoDescriptorLeft(File(dir, "made"))
                    FIRST_CALLS -> {
                        val file = File(dir, "first").also { it.writeBytes(ByteArray(4096)) }
                        measured = StrictCaseBodies.firstCalls(file)
                        null
                    }
                    HIT_64K -> {
                        val file = File(dir, "hit").also { it.writeBytes(ByteArray(1 shl 20)) }
                        measured = StrictCaseBodies.pacedReads(file, miss = false)
                        null
                    }
                    MISS_64K -> {
                        val file = File(dir, "miss").also { RandomAccessFile(it, "rw").use { f -> f.setLength(1L shl 30) } }
                        measured = StrictCaseBodies.pacedReads(file, miss = true)
                        null
                    }
                    else -> "no such case: $case"
                }
        } catch (e: Throwable) {
            failed = "threw $e"
        }
        // StrictMode tells a violation when the thread is back at its queue, and only to the policy it has then.
        main.postDelayed({
            StrictMode.setThreadPolicy(before)
            dir.deleteRecursively()
            val answer =
                when {
                    failed != null -> "FAILED $failed"
                    seen.isNotEmpty() -> "FAILED ${seen.size} disk access on the main thread: ${seen.joinToString(" | ")}"
                    else -> "OK $measured".trim()
                }
            reply(answer)
            main.postDelayed({ Process.killProcess(Process.myPid()) }, 100)
        }, 400)
    }
}
