package com.ditchoom.benchmark.file

import com.ditchoom.file.Durability
import kotlinx.coroutines.await
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.js.Promise

private val fs: dynamic = js("process.getBuiltinModule('fs')")

suspend fun main() {
    val dir = js("process.argv[2]") as String
    serve(NodeMachine, listOf(Ours(NodeMachine), NodePromises, NodeSync), dir)
}

private object NodeMachine : Machine {
    private val waiting = ArrayDeque<String>()
    private var wake: (String) -> Unit = { waiting.addLast(it) }

    init {
        val options: dynamic = js("({ input: process.stdin })")
        val lines: dynamic = js("process.getBuiltinModule('readline')").createInterface(options)
        lines.on("line") { line: String -> wake(line) }
    }

    override fun nowNs(): Long = (js("process.hrtime.bigint().toString()") as String).toLong()

    override fun cpuNs(): Long {
        val use: dynamic = js("process.cpuUsage()")
        return ((use.user as Double) + (use.system as Double)).toLong() * 1000
    }

    override val unit = "unknown"

    /** Node counts no allocations. */
    override suspend fun allocated(run: suspend () -> Unit): Long = 0

    override suspend fun nextLine(): String =
        waiting.removeFirstOrNull() ?: suspendCoroutine { next ->
            wake = {
                wake = { more -> waiting.addLast(more) }
                next.resume(it)
            }
        }
}

private fun sizes(shape: Shape) = shape.ops / shape.files

private fun flags(shape: Shape) = if (shape.what == What.Write) "r+" else "r"

/** `fs.promises`, as a Node program uses it. */
private object NodePromises : Contender {
    override val name = "fs-promises"

    private suspend fun wait(promise: dynamic): dynamic = promise.unsafeCast<Promise<Any?>>().await()

    override suspend fun run(
        shape: Shape,
        dir: String,
        times: Times,
    ) {
        if (shape.isLog) return log(shape, "$dir/log-node", times)
        coroutineScope {
            repeat(shape.files) { file ->
                launch {
                    val handle = wait(fs.promises.open("$dir/${fileName(shape.files, file)}", flags(shape)))
                    val buffer = bytes(shape.chunk)
                    repeat(sizes(shape)) {
                        val at = shape.placeOf(it).toDouble()
                        val start = NodeMachine.nowNs()
                        if (shape.what == What.Write) {
                            wait(handle.write(buffer, 0, shape.chunk, at))
                        } else {
                            wait(handle.read(buffer, 0, shape.chunk, at))
                        }
                        times.add(NodeMachine.nowNs() - start)
                    }
                    wait(handle.close())
                }
            }
        }
    }

    private suspend fun log(
        shape: Shape,
        path: String,
        times: Times,
    ) {
        val handle = wait(fs.promises.open(path, "w").then { h: dynamic -> h.close().then { fs.promises.open(path, "a") } })
        val records = Array<Any>(shape.group) { bytes(shape.chunk) as Any }
        repeat(shape.ops) {
            val start = NodeMachine.nowNs()
            if (shape.what == What.Gathered) wait(handle.writev(records)) else for (record in records) wait(handle.write(record))
            when (shape.durability) {
                Durability.InSystem -> Unit
                Durability.Ordered -> wait(handle.datasync())
                Durability.OnDisk -> wait(handle.sync())
            }
            times.add(NodeMachine.nowNs() - start)
        }
        wait(handle.close())
    }
}

/** `fs.readSync` and `fs.writeSync`: Node's ceiling, which holds up everything else in the program. */
private object NodeSync : Contender {
    override val name = "fs-sync"

    override suspend fun run(
        shape: Shape,
        dir: String,
        times: Times,
    ) {
        if (shape.isLog) return log(shape, "$dir/log-node", times)
        val open = List<Any>(shape.files) { fs.openSync("$dir/${fileName(shape.files, it)}", flags(shape)) }
        val buffer = bytes(shape.chunk)
        repeat(shape.ops) {
            val at = shape.placeOf(it / shape.files).toDouble()
            val start = NodeMachine.nowNs()
            if (shape.what == What.Write) {
                fs.writeSync(open[it % shape.files], buffer, 0, shape.chunk, at)
            } else {
                fs.readSync(open[it % shape.files], buffer, 0, shape.chunk, at)
            }
            times.add(NodeMachine.nowNs() - start)
        }
        for (fd in open) fs.closeSync(fd)
    }

    private fun log(
        shape: Shape,
        path: String,
        times: Times,
    ) {
        fs.writeFileSync(path, "")
        val fd = fs.openSync(path, "a")
        val records = Array<Any>(shape.group) { bytes(shape.chunk) as Any }
        repeat(shape.ops) {
            val start = NodeMachine.nowNs()
            if (shape.what == What.Gathered) fs.writevSync(fd, records) else for (record in records) fs.writeSync(fd, record)
            when (shape.durability) {
                Durability.InSystem -> Unit
                Durability.Ordered -> fs.fdatasyncSync(fd)
                Durability.OnDisk -> fs.fsyncSync(fd)
            }
            times.add(NodeMachine.nowNs() - start)
        }
        fs.closeSync(fd)
    }
}

private fun bytes(size: Int): dynamic = js("Buffer").alloc(size, 7)
