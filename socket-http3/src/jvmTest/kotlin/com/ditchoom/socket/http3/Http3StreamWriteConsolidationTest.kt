package com.ditchoom.socket.http3

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Every byte HTTP/3 puts on one of its streams goes through [Http3StreamWriter], whose entry points each send one value
 * with an encoder that states its exact size and writes straight into QUIC's send queue. A send elsewhere would be a
 * second place to get framing, sizing or the FIN wrong, so this guard keeps them in one file.
 *
 * Implemented as an **inventory ratchet** rather than a cleverer parse: the expected count of stream sends and writes per
 * file is enumerated below. Any new occurrence, or the disappearance of an expected one, fails, which is the point:
 * adding a send path should be a deliberate act.
 */
class Http3StreamWriteConsolidationTest {
    /** Files permitted to send or write on a stream, and how many times: the writer's six entry points. */
    private val sendSites = mapOf("Http3StreamWriter.kt" to 6)

    @Test
    fun onlyTheStreamWriterSendsOnAStream() {
        val commonMain = File(repoRoot(), "socket-http3/src/commonMain/kotlin")
        assertTrue(commonMain.isDirectory, "HTTP/3 commonMain is missing at $commonMain — guard is stale")

        val found = mutableMapOf<String, Int>()
        val sites = mutableListOf<String>()
        commonMain
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .forEach { file ->
                file.readText().split("\n").forEachIndexed { index, line ->
                    // Match the expression, not the prose: a KDoc that describes a send is not one.
                    if (line.isComment()) return@forEachIndexed
                    if (!STREAM_WRITE.containsMatchIn(line)) return@forEachIndexed
                    found[file.name] = (found[file.name] ?: 0) + 1
                    sites += "${file.name}:${index + 1}: ${line.trim()}"
                }
            }

        if (found != sendSites) {
            fail(
                "HTTP/3 stream-send inventory changed.\n" +
                    "expected: $sendSites\n" +
                    "found:    $found\n\n" +
                    "Route the send through Http3StreamWriter (writeFrame / writeBody / writeStreamType / " +
                    "writePushStreamHeader / writeEncoderInstruction / writeDecoderInstruction).\n\n" +
                    sites.joinToString("\n"),
            )
        }
    }

    /**
     * A line-comment or KDoc/block-comment body line. Deliberately crude — it can only ever cause the
     * guard to look at FEWER lines, and a real write call never begins with a comment marker.
     */
    private fun String.isComment(): Boolean {
        val t = trimStart()
        return t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
    }

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir"))
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile) return dir
            dir = dir.parentFile
        }
        fail("could not locate the repository root from ${System.getProperty("user.dir")}")
    }

    private companion object {
        /**
         * A stream-ish receiver's `.send(` or `.write(`. `buffer.write(...)` on a `WriteBuffer` is a different
         * method, so buffer receivers are deliberately not matched.
         */
        val STREAM_WRITE = Regex("""\b(\w*[Ss]tream|control|delegate|sink)\w*\.(send|write)\s*\(""")
    }
}
