@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.JdkErrnoTable
import com.ditchoom.sansio.Observer
import com.ditchoom.transport.AcceptFailed
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.FileInputStream
import kotlin.system.exitProcess

/**
 * The child JVM of [FullDescriptorTableTests], started under a low `ulimit -n`: a real listener in a process with no descriptor
 * left. Its first argument is its watchdog's time, its second the row.
 *
 * [BOUND_FIRST]: it says `PORT n`, then `FULL` once the table is full and `REFUSED f` each time its observer hears of an accept
 * the system refused, `f` the failure it was told. It waits for `FREE` on its input, closes what it held and says `FREED`; it
 * says `SERVED p` for each connection the listener delivers, `p` the client's port, and closes it. `TLS` on its input makes it
 * say `TABLE t`, the process's errno table as it is then, ask the JDK's management bean and say `JMX true`, build a TLS engine
 * and say `TLS true`.
 *
 * [FULL_FIRST]: it fills the table before it opened any socket and says `FULL`, tries to bind and says `OPEN-REFUSED e`. `FREE`
 * and `TLS` as above; `OPEN` makes it bind a listener, say `PORT n` and the three lines of `TLS` again.
 *
 * `END` ends it, a listener flow that failed ends it with the stack (exit code [FLOW_ENDED_EXIT]), and a watchdog halts it
 * otherwise (after printing every thread's stack, exit code [WATCHDOG_EXIT]), so the parent never has to stop it.
 */
object FullDescriptorTableChild {
    /** The exit code of the watchdog's halt; the parent names it. */
    const val WATCHDOG_EXIT = 3

    /** The exit code after the listener's flow ended with a failure, its stack printed. */
    const val FLOW_ENDED_EXIT = 4

    /** The second argument: the listener is bound before the table fills (the default). */
    const val BOUND_FIRST = "bound-first"

    /** The second argument: the table is full before the process opened any socket. */
    const val FULL_FIRST = "full-first"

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
            when (args.getOrElse(1) { BOUND_FIRST }) {
                BOUND_FIRST -> boundThenFull(input)
                else -> fullThenBound(input)
            }
        }
        exitProcess(0)
    }

    private val observer =
        Observer { fact ->
            if (fact is AcceptFailed) println("REFUSED ${fact.failure}")
        }

    private fun allocate() = PlatformTcpListener.allocate(TcpConfig.client(TransportConfig.Default.observe(Tcp.Info, observer)))

    /** Every descriptor the process may still have, held. */
    private fun fill(): List<FileInputStream> {
        val held = ArrayList<FileInputStream>()
        try {
            while (true) held += FileInputStream("/dev/null")
        } catch (_: java.io.IOException) {
            // the table is full
        }
        return held
    }

    private fun CoroutineScope.serve(flow: Flow<TcpConnection>) =
        launch(Dispatchers.Default) {
            try {
                flow.collect { connection ->
                    println("SERVED ${connection.remotePort()}")
                    connection.close()
                }
            } catch (ended: Throwable) {
                // The main thread sits in readLine and would never hear of it: the parent reads why the listener's flow ended.
                println("Exception: the listener's flow ended")
                ended.printStackTrace(System.out)
                System.out.flush()
                Runtime.getRuntime().halt(FLOW_ENDED_EXIT)
            }
        }

    /** `TABLE t`, `JMX true`, `TLS true`: what the process can still do after the shortage. */
    private fun sayWhatStillWorks() {
        val table =
            when (val now = hostErrnoTable()) {
                is JdkErrnoTable.Built -> "Built"
                JdkErrnoTable.NotLocalized -> "NotLocalized"
                is JdkErrnoTable.Unavailable -> "Unavailable: ${now.reason}"
            }
        println("TABLE $table")
        val bean =
            java.lang.management.ManagementFactory
                .getOperatingSystemMXBean()
        println("JMX ${bean.availableProcessors > 0}")
        val engine =
            javax.net.ssl.SSLContext
                .getInstance("TLS")
                .apply { init(null, null, null) }
                .createSSLEngine()
        println("TLS ${engine.supportedProtocols.any { it == "TLSv1.3" }}")
    }

    /** The listener is bound, then the table fills: an accept is refused. */
    private suspend fun CoroutineScope.boundThenFull(input: java.io.BufferedReader) {
        val server = allocate()
        val flow = server.bindLoopback()
        println("PORT ${server.port().number}")
        val serving = serve(flow)
        val held = fill()
        println("FULL")
        check(input.readLine() == "FREE")
        held.forEach { it.close() }
        println("FREED")
        check(input.readLine() == "TLS")
        sayWhatStillWorks()
        check(input.readLine() == "END")
        server.close()
        serving.cancelAndJoin()
    }

    /** The table is full before this process opened any socket: the first open is refused, and a later one works. */
    private suspend fun CoroutineScope.fullThenBound(input: java.io.BufferedReader) {
        val held = fill()
        println("FULL")
        try {
            allocate().bindLoopback()
            println("OPENED although the table was full")
        } catch (refused: Exception) {
            val failure = (refused as? com.ditchoom.transport.TransportException)?.failure
            println("OPEN-REFUSED $failure $refused".lineSequence().first())
        }
        check(input.readLine() == "FREE")
        held.forEach { it.close() }
        println("FREED")
        check(input.readLine() == "TLS")
        sayWhatStillWorks()
        check(input.readLine() == "OPEN")
        val server = allocate()
        val serving = serve(server.bindLoopback())
        println("PORT ${server.port().number}")
        sayWhatStillWorks()
        check(input.readLine() == "END")
        server.close()
        serving.cancelAndJoin()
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
