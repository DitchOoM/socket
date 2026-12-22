@file:OptIn(InternalQnetApi::class)

package com.ditchoom.udp.natives

import java.io.File
import java.util.Optional
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * A native that is misnamed, mistyped or missing fails at load, with a typed refusal that names it. Each JNI case runs in a child
 * JVM, against the library built with the fault (`QN_JNI_TEST_FAULTS`): a library loads once per class loader, and the fault is
 * in what it binds.
 */
class QnetLoadCheckTests {
    private val faultLibrary: String = checkNotNull(System.getProperty("qnet.faultLibrary")) { "qnet.faultLibrary is not set" }

    /** A Windows (or other) JVM has no `libditchoom_qnet`: the engine falls back to the JDK stack, and the load says so in a typed refusal. */
    // swallowed-cause-ok: the failure is the answer: no native library is built for this host
    private val hostHasQnet: Boolean = runCatching { QnetHost.ofThisJvm() }.isSuccess

    private fun loadInChildJvm(
        library: String,
        fault: String?,
    ): String {
        val javaBin = File(System.getProperty("java.home"), "bin/java").path
        val command =
            listOf(javaBin, "-cp", System.getProperty("java.class.path"), "com.ditchoom.udp.natives.QnetLoadProbeKt", library)
        val process =
            ProcessBuilder(command)
                .redirectErrorStream(true)
                .apply { if (fault != null) environment()["QN_JNI_FAULT"] = fault }
                .start()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS), "the child JVM did not finish: $output")
        return output.lines().last { it.isNotBlank() }
    }

    @Test
    fun aLibraryWhoseNativesAllBindLoads() {
        if (!hostHasQnet) return
        assertEquals("LOADED abi=${QnetLibrary.ABI_VERSION}", loadInChildJvm(faultLibrary, fault = null))
    }

    @Test
    fun aNativeTheKotlinClassDoesNotDeclareFailsTheLoadAndIsNamed() {
        if (!hostHasQnet) return
        assertEquals("MISSING noSuchNative", loadInChildJvm(faultLibrary, fault = "name"))
    }

    @Test
    fun aNativeBoundWithTheWrongDescriptorFailsTheLoadAndIsNamed() {
        if (!hostHasQnet) return
        assertEquals("MISSING close", loadInChildJvm(faultLibrary, fault = "signature"))
    }

    @Test
    fun aFileThatIsNotALibraryIsAnUnloadableRefusalNotAnUnsatisfiedLinkError() {
        val notALibrary = File.createTempFile("qnet", ".so").apply { deleteOnExit() }
        assertEquals("REFUSED LibraryUnloadable", loadInChildJvm(notALibrary.absolutePath, fault = null))
    }

    @Test
    fun theShippedLibraryLoadsAndAnswersItsAbiVersionThroughTheCheckedWay() {
        if (!hostHasQnet) {
            // No library for this host: the refusal is typed, never an UnsatisfiedLinkError or a crash.
            assertFailsWith<QnetLoadRefusal.NoQnetForHost> { QnetLibrary.jni() }
            return
        }
        val jni = QnetLibrary.jni()
        assertEquals(QnetLibrary.ABI_VERSION, jni.abiVersion())
        assertNotEquals(0, jni.specLayout())
        assertEquals("", jni.loadReport())
    }

    @Test
    fun anExportTheLibraryLacksFailsTheFfmLoadAndIsNamed() {
        // The check of the FFM binding is a function of the lookup: hand it one that has no `qn_renamed_function`.
        val checkExports = ffmCheckExports() ?: return
        val refusal =
            assertFailsWith<QnetLoadRefusal.MissingSymbol> {
                checkExports(listOf("qn_poller_open", "qn_renamed_function")) { name ->
                    if (name == "qn_renamed_function") Optional.empty<Any>() else Optional.of(name)
                }
            }
        assertEquals(listOf("qn_renamed_function"), refusal.missing)
        assertEquals(QnetLoadRefusal.Binding.Ffm, refusal.binding)
    }

    /** `FfmQnet.checkExports`, where the FFM tier is on this JVM's classpath (JDK 21 and newer, java21 output present). */
    private fun ffmCheckExports(): ((List<String>, (String) -> Optional<*>) -> Unit)? {
        val ffm =
            try {
                Class.forName("com.ditchoom.udp.natives.FfmQnet", false, javaClass.classLoader)
            } catch (_: ClassNotFoundException) {
                return null
            } catch (_: UnsupportedClassVersionError) {
                return null
            }
        val method = ffm.getMethod("checkExports", List::class.java, kotlin.jvm.functions.Function1::class.java)
        val instance = ffm.getField("INSTANCE").get(null)
        return { names, find ->
            try {
                method.invoke(instance, names, find)
            } catch (e: java.lang.reflect.InvocationTargetException) {
                throw e.targetException
            }
        }
    }
}
