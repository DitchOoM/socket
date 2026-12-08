package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.core.observe.TraceMark
import com.ditchoom.socket.quic.core.observe.TraceSection
import com.ditchoom.socket.quic.core.observe.traceBegin
import com.ditchoom.socket.quic.core.observe.traceEnd
import java.io.File
import java.net.URLClassLoader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * The Android code that runs at class init or on every loop pass holds on a JVM running Android unit tests, whichever
 * stub `android.jar` it has: AGP's mockable jar with default values, where `Looper.getMainLooper()` answers null and
 * `Trace` does nothing, and the SDK's own, where every method throws `RuntimeException("Stub!")`. The second is loaded
 * in a class loader of its own, beside a fresh copy of this module's classes.
 */
class StubAndroidJarTests {
    @Test
    fun aStubWithoutAMainLooperMarksMainThreadCallersByDispatcher() {
        assertEquals<MainThreads>(MainThreads.ByDispatcher, mainThreadsOfThisRuntime)
    }

    @Test
    fun aStubThatThrowsMarksMainThreadCallersByDispatcher() {
        withThrowingStubs { loader ->
            val threads = loader.loadClass("$EDGE.MainThreads_androidKt").getMethod("getMainThreadsOfThisRuntime").invoke(null)
            assertEquals("$EDGE.MainThreads\$ByDispatcher", threads.javaClass.name)
        }
    }

    @Test
    fun aLoopPassOnAStubThatDoesNothingDoesNotThrow() {
        traceEnd(traceBegin(TraceSection.LoopPass))
    }

    @Test
    fun aLoopPassTracesNothingOnAStubThatThrows() {
        withThrowingStubs { loader ->
            val trace = loader.loadClass("$OBSERVE.SystemTrace_androidKt")
            val section = loader.loadClass("$OBSERVE.TraceSection")
            val mark = loader.loadClass("$OBSERVE.TraceMark")
            val loopPass = section.enumConstants.single { (it as Enum<*>).name == TraceSection.LoopPass.name }
            val opened = trace.getMethod("traceBegin", section).invoke(null, loopPass)
            assertEquals(TraceMark.Skipped.name, (opened as Enum<*>).name)
            trace.getMethod("traceEnd", mark).invoke(null, opened)
        }
    }

    /** Runs [block] with this test's classpath, its mockable `android.jar` swapped for the SDK's throwing one. */
    private fun withThrowingStubs(block: (ClassLoader) -> Unit) {
        val stubJar = File(System.getProperty(STUB_JAR_PROPERTY) ?: fail("the build passes -D$STUB_JAR_PROPERTY"))
        val classpath =
            System
                .getProperty("java.class.path")
                .split(File.pathSeparator)
                .map(::File)
        val mockable = classpath.filter { it.name == "android.jar" }
        assertEquals(1, mockable.size, "the unit-test classpath carries one android.jar, the mockable one: $classpath")
        val urls = (classpath - mockable.toSet() + stubJar).map { it.toURI().toURL() }.toTypedArray()
        URLClassLoader(urls, ClassLoader.getSystemClassLoader().parent).use(block)
    }

    private companion object {
        const val STUB_JAR_PROPERTY = "socket.androidStubJar"
        const val EDGE = "com.ditchoom.socket.quic.core.edge"
        const val OBSERVE = "com.ditchoom.socket.quic.core.observe"
    }
}
