package com.ditchoom.tcp

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.io.FileInputStream
import kotlin.system.exitProcess

/**
 * The child JVM of [FullDescriptorTableTests], started under a low `ulimit -n`: a real listener whose process has no descriptor left
 * to give an accepted connection. It says `PORT n`, then `FULL` once the table is full, waits for `FREE` on its input, closes what it
 * held, and says `SERVED` when the listener delivers the connection that came while the table was full. It ends by itself: a
 * watchdog halts it, so the parent never has to stop it.
 */
object FullDescriptorTableChild {
    @JvmStatic
    fun main(args: Array<String>) {
        val watchdog = java.util.Timer(true)
        watchdog.schedule(
            object : java.util.TimerTask() {
                override fun run() = Runtime.getRuntime().halt(3)
            },
            args.first().toLong(),
        )
        val input = System.`in`.bufferedReader()
        runBlocking {
            val server = PlatformTcpListener.allocate()
            val flow = server.bindLoopback()
            println("PORT ${server.port().number}")
            val served = this.async(kotlinx.coroutines.Dispatchers.Default) { flow.first() }
            val held = ArrayList<FileInputStream>()
            try {
                while (true) held += FileInputStream("/dev/null")
            } catch (_: java.io.IOException) {
                // the table is full: the next accept has no descriptor to take
            }
            println("FULL")
            check(input.readLine() == "FREE")
            held.forEach { it.close() }
            served.await().close()
            println("SERVED")
            server.close()
        }
        exitProcess(0)
    }
}
