package com.ditchoom.api.ksp

import com.google.devtools.ksp.processing.SymbolProcessorProvider
import com.tschuchort.compiletesting.JvmCompilationResult
import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import com.tschuchort.compiletesting.configureKsp
import com.tschuchort.compiletesting.kspSourcesDir
import com.tschuchort.compiletesting.useKsp2
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private val CALL_SOURCE =
    "Call.kt" to
        """
        package test
        @Target(AnnotationTarget.FUNCTION) annotation class Call
        """.trimIndent()

private val RUNTIME_STUB =
    "Stub.kt" to
        """
        package test
        object NoRoute
        /** What a runtime hands the loop: the route's text (one reused text) and the next message, or null at the end. */
        class IncomingFrom<R, M>(private val text: CharSequence, private val count: Int, private val message: M) {
            private var left = count
            val routeText: CharSequence get() = text
            fun next(): M? = if (left-- > 0) message else null
        }
        """.trimIndent()

private fun compile(
    provider: SymbolProcessorProvider,
    vararg sources: Pair<String, String>,
    classpath: List<File> = emptyList(),
): Pair<JvmCompilationResult, Map<String, String>> {
    val compilation =
        KotlinCompilation().apply {
            this.sources = (listOf(CALL_SOURCE, RUNTIME_STUB) + sources).map { (n, t) -> SourceFile.kotlin(n, t) }
            inheritClassPath = true
            this.classpaths += classpath
            jvmTarget = "17"
            messageOutputStream = System.out
            useKsp2()
            configureKsp { symbolProcessorProviders += provider }
        }
    val result = compilation.compile()
    val generated =
        compilation.kspSourcesDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.associate {
            it.name to
                it.readText()
        }
    return result to generated
}

private fun JvmCompilationResult.call(
    className: String,
    method: String,
): Any? = classLoader.loadClass(className).getMethod(method).invoke(null)

class PartRulesTest {
    private val source =
        """
        package sample
        import test.Call
        @JvmInline value class UserId(val value: Long)
        @JvmInline value class Tag(val text: String)
        @JvmInline value class Wrapped(val id: UserId)
        enum class Color { Red, Green }
        interface Api {
            @Call fun a(p: Long)
            @Call fun b(p: Int)
            @Call fun c(p: Short)
            @Call fun d(p: Byte)
            @Call fun e(p: String)
            @Call fun f(p: Color)
            @Call fun g(p: UserId)
            @Call fun h(p: Tag)
            @Call fun i(p: Wrapped)
        }
        private val bad = mutableListOf<String>()
        private fun <T> same(label: String, v: T, write: (T) -> String, read: (CharSequence) -> Any) {
            val text = write(v)
            val back = read(text)
            if (back != v) bad += "${'$'}label ${'$'}v -> ${'$'}text -> ${'$'}back"
        }
        private fun invalid(label: String, text: String, read: (CharSequence) -> Any) {
            val back = read(text)
            if (back != "INVALID") bad += "${'$'}label accepted '${'$'}text' as ${'$'}back"
        }
        private fun refused(label: String, write: () -> String) {
            try { write(); bad += "${'$'}label wrote it" } catch (e: IllegalArgumentException) { }
        }
        fun run(): List<String> {
            for (v in listOf(0L, 1L, -1L, 42L, Long.MAX_VALUE, Long.MIN_VALUE)) same("Long", v, ::writeA, ::readA)
            for (v in listOf(0, -1, Int.MAX_VALUE, Int.MIN_VALUE)) same("Int", v, ::writeB, ::readB)
            for (v in listOf(0.toShort(), Short.MAX_VALUE, Short.MIN_VALUE)) same("Short", v, ::writeC, ::readC)
            for (v in listOf(0.toByte(), Byte.MAX_VALUE, Byte.MIN_VALUE)) same("Byte", v, ::writeD, ::readD)
            for (v in listOf("a", "hello world", "a-b_c", "ünï")) same("String", v, ::writeE, ::readE)
            for (v in Color.entries) same("Color", v, ::writeF, ::readF)
            for (v in listOf(UserId(7), UserId(-9), UserId(Long.MIN_VALUE))) same("UserId", v, ::writeG, ::readG)
            for (v in listOf(Tag("x"), Tag("room 1"))) same("Tag", v, ::writeH, ::readH)
            for (v in listOf(Wrapped(UserId(5)))) same("Wrapped", v, ::writeI, ::readI)
            for (t in listOf("", "-", "-0", "007", "+5", "1e3", " 1", "1 ", "0x1", "9223372036854775808", "-9223372036854775809", "1.0", "--1")) {
                invalid("Long", t, ::readA)
                invalid("UserId", t, ::readG)
            }
            for (t in listOf("2147483648", "-2147483649")) invalid("Int", t, ::readB)
            for (t in listOf("32768", "-32769")) invalid("Short", t, ::readC)
            for (t in listOf("128", "-129")) invalid("Byte", t, ::readD)
            for (t in listOf("", "a/b", "a+b", "#", "+")) invalid("String", t, ::readE)
            for (t in listOf("", "red", "Blue", "Red ")) invalid("Color", t, ::readF)
            refused("empty", { writeE("") })
            refused("slash", { writeE("a/b") })
            refused("plus", { writeH(Tag("a+b")) })
            return bad
        }
        """.trimIndent()

    @Test
    fun everyKindOfPartRoundTripsAndOnlyCanonicalTextReadsBack() {
        val (result, _) = compile(PartsProvider(PartPolicy.Strict), "Api.kt" to source)
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode, result.messages)
        val bad = result.call("sample.ApiKt", "run") as List<*>
        assertEquals(emptyList<Any?>(), bad)
    }

    @Test
    fun anHttpPathMayHoldSeparatorsInTextBecauseTheProtocolEscapesThem() {
        val (result, _) =
            compile(
                PartsProvider(PartPolicy(separatorsInText = true, displayScalars = false)),
                "Api.kt" to
                    """
                    package sample
                    import test.Call
                    interface Api { @Call fun e(p: String) }
                    fun run(): List<String> = listOf(writeE("a/b+c#d"), readE("a/b").toString(), readE("").toString())
                    """.trimIndent(),
            )
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode, result.messages)
        assertEquals(listOf("a/b+c#d", "a/b", "INVALID"), result.call("sample.ApiKt", "run"))
    }

    @Test
    fun aTypeThatIsNoPartIsRefusedAtItsParameterWithWhatToWriteInstead() {
        val (result, generated) =
            compile(
                PartsProvider(PartPolicy.Strict),
                "Api.kt" to
                    """
                    package sample
                    import test.Call
                    class Point(val x: Int)
                    interface Api {
                        @Call fun a(p: Point)
                        @Call fun b(p: Double)
                        @Call fun c(p: Long?)
                    }
                    """.trimIndent(),
            )
        assertEquals(KotlinCompilation.ExitCode.COMPILATION_ERROR, result.exitCode)
        assertTrue(result.messages.contains("sample.Point cannot be a path part or topic level"), result.messages)
        assertTrue(result.messages.contains("Api.kt:6"), result.messages)
        assertTrue(result.messages.contains("kotlin.Double cannot be a path part"), result.messages)
        assertTrue(result.messages.contains("cannot be null"), result.messages)
        assertTrue(generated.isEmpty(), "nothing is generated for a refused API: ${generated.keys}")
    }
}

private const val CODEC_PRELUDE = """
    package sample
    import com.ditchoom.buffer.ReadBuffer
    import com.ditchoom.buffer.WriteBuffer
    import com.ditchoom.buffer.codec.Codec
    import com.ditchoom.buffer.codec.DecodeContext
    import com.ditchoom.buffer.codec.EncodeContext
    import com.ditchoom.buffer.codec.WireSize
    import com.ditchoom.buffer.codec.annotations.ProtocolMessage
    import com.ditchoom.buffer.codec.annotations.UseCodec
    import test.Call
    abstract class Stub<T> : Codec<T> {
        override val wireSize: WireSize get() = error("test")
        override fun encode(buffer: WriteBuffer, value: T, context: EncodeContext) = error("test")
        override fun decode(buffer: ReadBuffer, context: DecodeContext): T = error("test")
    }
"""

private fun withPrelude(source: String) = CODEC_PRELUDE.trimIndent() + "\n" + source.trimIndent()

/** What buffer's `@UseCodec` is on its integration branch (a class or interface target, repeatable); the published alpha has a parameter target only. */
private val USE_CODEC_SHIM =
    "UseCodecShim.kt" to
        """
        package com.ditchoom.buffer.codec.annotations
        @Target(AnnotationTarget.VALUE_PARAMETER, AnnotationTarget.CLASS)
        @Retention(AnnotationRetention.BINARY)
        @Repeatable
        annotation class UseCodec(val codec: kotlin.reflect.KClass<*>)
        """.trimIndent()

class CodecLookupTest {
    @Test
    fun parameterThenInterfaceThenTypeThenTheMessagesOwnCodecThenTheProtocolsOwn() {
        val (result, generated) =
            compile(
                CodecsProvider(),
                USE_CODEC_SHIM,
                "Api.kt" to
                    withPrelude(
                        """
                    @ProtocolMessage data class Plain(val a: Int)
                    class Mine(val a: Int)
                    class Theirs(val a: Int)
                    @UseCodec(OnTypeCodec::class) class OnType(val a: Int)
                    object MineCodec : Stub<Mine>()
                    object TheirsCodec : Stub<Theirs>()
                    object ParamCodec : Stub<Theirs>()
                    object OnTypeCodec : Stub<OnType>()
                    interface Api {
                        @Call fun plain(p: Plain)
                        @Call fun text(p: String)
                        @Call fun type(p: OnType)
                    }
                    @UseCodec(MineCodec::class)
                    @UseCodec(TheirsCodec::class)
                    interface Api2 {
                        @Call fun mine(p: Mine)
                        @Call fun theirs(p: Theirs)
                        @Call fun param(@UseCodec(ParamCodec::class) p: Theirs)
                    }
                    fun kinds(): List<String> = kindsOfApi + kindsOfApi2
                    """,
                    ),
            )
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode, result.messages)
        assertEquals(
            listOf(
                "plain:Generated/PlainCodec",
                "text:BuiltIn/text",
                "type:Named/Type/OnTypeCodec",
                "mine:Named/Interface/MineCodec",
                "theirs:Named/Interface/TheirsCodec",
                "param:Named/Parameter/ParamCodec",
            ),
            result.call("sample.ApiKt", "kinds"),
            generated.keys.toString(),
        )
    }

    @Test
    fun noCodecIsABuildErrorAtTheParameterNamingThePlacesToPutOne() {
        val (result, generated) =
            compile(
                CodecsProvider(),
                USE_CODEC_SHIM,
                "Api.kt" to
                    withPrelude(
                        """
                    class Nobody(val a: Int)
                    interface Api {
                        @Call fun ok(p: String)
                        @Call fun lost(p: Nobody)
                    }
                    """,
                    ),
            )
        assertEquals(KotlinCompilation.ExitCode.COMPILATION_ERROR, result.exitCode)
        assertTrue(
            result.messages.contains(
                "Nobody has no codec: add @ProtocolMessage or @Packed, or @UseCodec on the type, the interface or this parameter",
            ),
            result.messages,
        )
        assertTrue(result.messages.contains("Api.kt:"), result.messages)
        assertTrue(generated.isEmpty(), generated.keys.toString())
    }
}

private const val MODEL_A =
    """
    package model
    import com.ditchoom.buffer.codec.annotations.ProtocolMessage
    import com.ditchoom.buffer.codec.annotations.UseCodec
    @ProtocolMessage data class Reading(val v: Int)
    @JvmInline value class SensorId(val value: Long)
    @JvmInline value class RoomId(val value: Int)
    data class Floor(val building: Int, val level: Int)
    object ReadingCodec : sample.Stub<Reading>()
    """

class ReceiveLoopsTest {
    private fun module(
        provider: SymbolProcessorProvider,
        vararg sources: Pair<String, String>,
        classpath: List<File> = emptyList(),
    ) = compile(provider, *sources, classpath = classpath)

    private val prelude = withPrelude("")

    private val stubSource = "Prelude.kt" to prelude

    private fun a() =
        module(
            LoopsProvider(),
            stubSource,
            "ModelA.kt" to MODEL_A.trimIndent(),
            "SensorsA.kt" to
                """
                package sensors
                import model.*
                import test.Call
                interface SensorsA {
                    @Call fun alerts(id: SensorId, m: Reading)
                }
                """.trimIndent(),
        )

    @Test
    fun theLoopOfAPairIsWrittenNextToTheMessageByTheModuleThatDeclaresIt() {
        val (result, generated) = a()
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode, result.messages)
        assertTrue("ReadingLoop.kt" in generated, generated.keys.toString())
        assertTrue("ReadingFromSensorIdLoop.kt" in generated, generated.keys.toString())
        assertEquals("alerts=readEach", result.call("sensors.SensorsAClientKt", "getLoopsOfSensorsA"))
    }

    @Test
    fun twoModulesThatReadTheSamePairNeverWriteOneFunctionTwice() {
        val (resultA, _) = a()
        assertEquals(KotlinCompilation.ExitCode.OK, resultA.exitCode, resultA.messages)
        val dirA = listOf(resultA.outputDirectory)

        fun other(name: String) =
            module(
                LoopsProvider(),
                "$name.kt" to
                    """
                    package other$name
                    import model.*
                    import test.Call
                    @JvmInline value class Local(val value: Long)
                    interface Sensors$name {
                        @Call fun same(id: SensorId, m: Reading)
                        @Call fun none(m: Reading)
                        @Call fun mine(id: Local, m: Reading)
                    }
                    fun run(): List<String> {
                        val out = ArrayList<String>()
                        test.IncomingFrom<SensorId, Reading>("42", 2, Reading(1)).readEach { id, r -> out += "${'$'}{id.value}:${'$'}{r.v}" }
                        ownMine(test.IncomingFrom<Local, Reading>("-7", 1, Reading(2))) { id, r -> out += "${'$'}{id.value}:${'$'}{r.v}" }
                        ownMine(test.IncomingFrom<Local, Reading>("x", 1, Reading(3))) { id, r -> out += "never${'$'}id${'$'}r" }
                        return out
                    }
                    """.trimIndent(),
                classpath = dirA,
            )
        val (resultB, generatedB) = other("B")
        val (resultC, generatedC) = other("C")
        assertEquals(KotlinCompilation.ExitCode.OK, resultB.exitCode, resultB.messages)
        assertEquals(KotlinCompilation.ExitCode.OK, resultC.exitCode, resultC.messages)
        // What A wrote is found, so B and C write no public loop; what is theirs alone is private to their file.
        assertEquals(emptyList<String>(), generatedB.keys.filter { it.endsWith("Loop.kt") }, generatedB.keys.toString())
        assertEquals(emptyList<String>(), generatedC.keys.filter { it.endsWith("Loop.kt") }, generatedC.keys.toString())
        assertEquals(
            "same=readEach,none=readEach,mine=readEachSensorsBLocalReading",
            resultB.call("otherB.SensorsBClientKt", "getLoopsOfSensorsB"),
        )
        assertEquals(listOf("42:1", "42:1", "-7:2"), resultB.call("otherB.BKt", "run"))
        assertEquals(listOf("42:1", "42:1", "-7:2"), resultC.call("otherC.CKt", "run"))
    }

    @Test
    fun aMessageOfALibraryWhoseModuleWroteNoLoopIsABuildErrorNamingTheModule() {
        val (resultA, _) =
            compile(
                CodecsProvider(),
                stubSource,
                "ModelA.kt" to MODEL_A.trimIndent(),
            )
        assertEquals(KotlinCompilation.ExitCode.OK, resultA.exitCode, resultA.messages)
        val (result, generated) =
            module(
                LoopsProvider(),
                "B.kt" to
                    """
                    package b
                    import model.*
                    import test.Call
                    interface Sensors { @Call fun none(m: Reading) }
                    """.trimIndent(),
                classpath = listOf(resultA.outputDirectory),
            )
        // Reading's module ran no loop writer here (CodecsProvider has none), so a module that is not its own cannot write it.
        assertEquals(KotlinCompilation.ExitCode.COMPILATION_ERROR, result.exitCode)
        assertTrue(result.messages.contains("Reading (model.Reading) has no receive loop"), result.messages)
        assertTrue(result.messages.contains("Apply loops-test to the module that declares it"), result.messages)
        assertTrue(generated.isEmpty(), generated.keys.toString())
    }
}

class ReceiveLoopsAllocationTest {
    @Test
    fun aLoopWithAValueClassRouteCostsNoBytesForEachMessage() {
        val (result, _) =
            compile(
                LoopsProvider(),
                "Prelude.kt" to withPrelude(""),
                "ModelA.kt" to MODEL_A.trimIndent(),
                "Api.kt" to
                    """
                    package sensors
                    import model.*
                    import test.Call
                    import test.IncomingFrom
                    interface Api { @Call fun alerts(id: SensorId, m: Reading) }
                    private val mx = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
                    private var sink = 0L
                    fun measure(n: Int): Long {
                        val tid = Thread.currentThread().id
                        val source = IncomingFrom<SensorId, Reading>("42", n, Reading(1))
                        var sum = 0L
                        val before = mx.getThreadAllocatedBytes(tid)
                        source.readEach { id, r -> sum += id.value + r.v }
                        val after = mx.getThreadAllocatedBytes(tid)
                        sink += sum
                        return after - before
                    }
                    """.trimIndent(),
            )
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode, result.messages)
        val measure = result.classLoader.loadClass("sensors.ApiKt").getMethod("measure", Int::class.javaPrimitiveType)

        fun bytes(n: Int) = measure.invoke(null, n) as Long
        repeat(30) { bytes(20_000) }
        val base = (1..5).minOf { bytes(0) }
        val loaded = (1..5).minOf { bytes(100_000) }
        assertEquals(0L, loaded - base, "bytes over an empty loop for 100000 messages (base $base)")
    }
}
