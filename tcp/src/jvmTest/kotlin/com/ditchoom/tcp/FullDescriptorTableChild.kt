@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.sansio.Observer
import com.ditchoom.transport.AcceptFailed
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.FileInputStream
import kotlin.system.exitProcess

/**
 * The child JVM of [FullDescriptorTableTests], started under a low `ulimit -n`: a real listener whose process has no descriptor left
 * to give an accepted connection. It says `PORT n`, then `FULL` once the table is full and `REFUSED` each time its observer hears of
 * an accept the system refused. It waits for `FREE` on its input, closes what it held and says `FREED`; it says `SERVED p` for each
 * connection the listener delivers, `p` the client's port, and closes it. `END` on its input ends it, and a watchdog halts it
 * otherwise (after printing every thread's stack, exit code [WATCHDOG_EXIT]), so the parent never has to stop it.
 */
object FullDescriptorTableChild {
    /** The exit code of the watchdog's halt; the parent names it. */
    const val WATCHDOG_EXIT = 3

    @JvmStatic
    fun main(args: Array<String>) {
        val watchdog = java.util.Timer(true)
        watchdog.schedule(
            object : java.util.TimerTask() {
                override fun run() {
                    // Say where every thread is before ending: a child that ends silently leaves the parent nothing to explain.
                    println("WATCHDOG after ${args.first()} ms, thread stacks follow")
                    for ((thread, frames) in Thread.getAllStackTraces()) {
                        println("THREAD ${thread.name} ${thread.state}")
                        frames.forEach { println("    at $it") }
                    }
                    System.out.flush()
                    Runtime.getRuntime().halt(WATCHDOG_EXIT)
                }
            },
            args.first().toLong(),
        )
        val input = System.`in`.bufferedReader()
        loadEveryClass()
        runBlocking {
            val observer =
                Observer { fact ->
                    if (fact is AcceptFailed) println("REFUSED")
                }
            val server = PlatformTcpListener.allocate(TcpConfig.client(TransportConfig.Default.observe(Tcp.Info, observer)))
            val flow = server.bindLoopback()
            println("PORT ${server.port().number}")
            val serving =
                launch(Dispatchers.Default) {
                    flow.collect { connection ->
                        println("SERVED ${connection.remotePort()}")
                        connection.close()
                    }
                }
            val held = ArrayList<FileInputStream>()
            try {
                while (true) held += FileInputStream("/dev/null")
            } catch (_: java.io.IOException) {
                // the table is full: the next accept has no descriptor to take
            }
            println("FULL")
            check(input.readLine() == "FREE")
            held.forEach { it.close() }
            println("FREED")
            check(input.readLine() == "END")
            server.close()
            serving.cancelAndJoin()
        }
        exitProcess(0)
    }

    /**
     * Loading a class from a directory opens a file, which a full table refuses (a NoClassDefFoundError in the accept path); a process
     * under a low limit has what it will run already loaded. Every class of the class path is loaded, not initialized.
     */
    private fun loadEveryClass() {
        for (entry in System.getProperty("java.class.path").split(File.pathSeparator)) {
            val root = File(entry)
            val names =
                if (root.isDirectory) {
                    root
                        .walkTopDown()
                        .filter { it.extension == "class" }
                        .map { it.relativeTo(root).path }
                        .toList()
                } else if (root.isFile) {
                    java.util.zip.ZipFile(root).use { zip ->
                        zip
                            .entries()
                            .asSequence()
                            .map { it.name }
                            .filter { it.endsWith(".class") }
                            .toList()
                    }
                } else {
                    emptyList()
                }
            for (name in names) {
                if (name.startsWith("META-INF") || name.endsWith("module-info.class")) continue
                val className = name.removeSuffix(".class").replace(File.separatorChar, '.').replace('/', '.')
                try {
                    Class.forName(className, false, FullDescriptorTableChild::class.java.classLoader)
                    // swallowed-cause-ok: a class whose own dependency is not on this class path: the accept does not run it
                } catch (_: Throwable) {
                }
            }
        }
    }
}
