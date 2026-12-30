package com.ditchoom.io

import com.sun.jdi.Bootstrap
import com.sun.jdi.ClassType
import com.sun.jdi.ThreadReference
import com.sun.jdi.VMDisconnectedException
import com.sun.jdi.VirtualMachine
import com.sun.jdi.event.BreakpointEvent
import com.sun.jdi.event.ClassPrepareEvent
import com.sun.jdi.event.VMDeathEvent
import com.sun.jdi.event.VMDisconnectEvent
import com.sun.jdi.request.EventRequest
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Two threads whose first buffers enter `java.lang.foreign` at two places wait for each other for ever on JDK 21 ([ForeignMemory]). Seen as a
 * TCP connection that never read a byte: the accepted side's first pooled slab against the client's first `BufferFactory.Default` buffer.
 */
class ForeignMemoryTests {
    /** What the debugger did, so that a child that hangs is told from a debugger that never let it go. */
    @Volatile
    private var held = "the loop's thread was never held"

    /**
     * The order is forced, not hoped for: a debugger holds the loop's thread inside `MemorySessionImpl`'s initialiser until the app's thread
     * stands still inside `MemorySegment`'s, and lets it go then. Without [ForeignMemory] in the open neither comes back on JDK 21.
     */
    @Test
    fun twoFirstBuffersOnTwoThreadsBothComeBackAfterAnOpen() {
        if (Runtime.version().feature() < 21) return
        val connector = Bootstrap.virtualMachineManager().defaultConnector()
        val how = connector.defaultArguments()
        how.getValue("main").setValue(ForeignMemoryChild::class.java.name)
        how.getValue("options").setValue("-cp \"${System.getProperty("java.class.path")}\" $OPEN_UNSAFE")
        val vm = connector.launch(how)
        val output = StringBuilder()
        val reader = thread(isDaemon = true) { linesOf(vm.process().inputStream) { output.appendLine(it) } }
        thread(isDaemon = true) { linesOf(vm.process().errorStream) { output.appendLine(it) } }
        val events = thread(isDaemon = true) { holdTheLoopInsideTheInitialiser(vm) }
        try {
            val ended = vm.process().waitFor(LIMIT_SECONDS, TimeUnit.SECONDS)
            assertTrue(ended, if (ended) "" else "neither thread came back ($held); they stand at:\n${standing(vm)}")
            reader.join()
            events.join()
            assertContains(output, "both came back")
        } finally {
            vm.process().destroyForcibly()
        }
    }

    /** Whatever the JDK: once an open was prepared, no class of the circles is left to initialise. */
    @Test
    fun anOpenLeavesNoClassOfTheCirclesToInitialise() {
        if (Runtime.version().feature() < 21) return
        val java = System.getProperty("java.home") + "/bin/java"
        val classes = listOf("-cp", System.getProperty("java.class.path"), ForeignMemoryChild::class.java.name)
        val command = listOf(java) + OPEN_UNSAFE.split(' ') + classes
        val child = ProcessBuilder(command).redirectErrorStream(true).start()
        val said = child.inputStream.bufferedReader().readText()
        assertEquals(0, child.waitFor(), said)
        assertContains(said, "left to initialise: []")
    }

    private fun holdTheLoopInsideTheInitialiser(vm: VirtualMachine) {
        val requests = vm.eventRequestManager()
        requests
            .createClassPrepareRequest()
            .apply {
                addClassFilter(SESSION)
                setSuspendPolicy(EventRequest.SUSPEND_ALL)
            }.enable()
        try {
            while (true) {
                val set = vm.eventQueue().remove()
                var letGo = false
                for (event in set) {
                    when (event) {
                        is ClassPrepareEvent -> {
                            val initialiser = event.referenceType().methodsByName("<clinit>").single()
                            requests
                                .createBreakpointRequest(initialiser.location())
                                .apply { setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD) }
                                .enable()
                        }
                        is BreakpointEvent ->
                            if (event.thread().name() == LOOP) {
                                held = "the loop's thread is held in the initialiser"
                                letTheAppRunUntilItStands(vm)
                                letGo = true
                            }
                        is VMDeathEvent, is VMDisconnectEvent -> return
                    }
                }
                set.resume()
                if (letGo) held = "the loop's thread was held in the initialiser and let go"
            }
        } catch (_: VMDisconnectedException) {
            // The child ended.
        }
    }

    private fun letTheAppRunUntilItStands(vm: VirtualMachine) {
        val child = vm.classesByName(ForeignMemoryChild::class.java.name).single() as ClassType
        child.setValue(child.fieldByName("appMayGo"), vm.mirrorOf(true))
        val app = vm.allThreads().single { it.name() == APP }
        var last = ""
        var same = 0
        while (same < STANDS_AFTER) {
            val now = app.at()
            same = if (now == last && "java.lang.foreign.MemorySegment.<clinit>" in now) same + 1 else 0
            last = now
            Thread.yield()
        }
    }

    private fun standing(vm: VirtualMachine): String =
        vm.allThreads().filter { it.name() == APP || it.name() == LOOP }.joinToString("\n") { "${it.name()}: ${it.at()}" }

    private fun ThreadReference.at(): String {
        suspend()
        return try {
            frames().take(FRAMES).joinToString(" < ") {
                val here = it.location()
                "${here.declaringType().name()}.${here.method().name()}:${here.codeIndex()}"
            }
        } finally {
            resume()
        }
    }

    private fun linesOf(
        stream: InputStream,
        each: (String) -> Unit,
    ) = stream.bufferedReader().forEachLine(action = each)

    private companion object {
        const val SESSION = "jdk.internal.foreign.MemorySessionImpl"
        const val OPEN_UNSAFE = "--add-exports java.base/jdk.internal.misc=ALL-UNNAMED"

        /** Only a hang lasts this long. */
        const val LIMIT_SECONDS = 20L

        /** So many looks in a row, each a stop and a start of the thread, that find it at the same instruction. */
        const val STANDS_AFTER = 50
        const val FRAMES = 6
    }
}
