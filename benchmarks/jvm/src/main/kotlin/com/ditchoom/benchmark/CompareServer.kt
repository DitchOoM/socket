package com.ditchoom.benchmark

import java.io.File

/** `server/compare-server.mjs` in a process of its own, for as long as the comparison runs. Its files come from the build (`httpClientCompare`). */
internal class CompareServer private constructor(
    val process: Process,
    val port: Int,
) : AutoCloseable {
    override fun close() = process.destroy()

    companion object {
        fun start(): CompareServer {
            val command = listOf("node", file("compare.server"), file("compare.key"), file("compare.cert"))
            val process = ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start()
            val line = process.inputReader().readLine()
            val port = line?.removePrefix("PORT ")?.toIntOrNull()
            if (port == null) {
                process.destroy()
                error("the server did not start: $line")
            }
            return CompareServer(process, port)
        }

        private fun file(property: String): String {
            val file = File(System.getProperty(property))
            check(file.isFile) { "$property: no file $file" }
            return file.path
        }
    }
}
