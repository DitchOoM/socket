package com.ditchoom.http.ksp

import com.tschuchort.compiletesting.JvmCompilationResult
import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import com.tschuchort.compiletesting.configureKsp
import com.tschuchort.compiletesting.kspSourcesDir
import com.tschuchort.compiletesting.useKsp2
import org.intellij.lang.annotations.Language
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The processor against real compilations: generated sources match their golden files and compile against :http, and
 * every unsupported shape is a compile error naming the problem at its declaration.
 */
class ProcessorTest {
    private class Compiled(
        val result: JvmCompilationResult,
        val generated: Map<String, String>,
    )

    private fun compile(vararg sources: Pair<String, String>): Compiled {
        val compilation =
            KotlinCompilation().apply {
                this.sources = sources.map { (name, text) -> SourceFile.kotlin(name, text) }
                inheritClassPath = true
                // Outcome and Exchange.receive are inline, in Java 17 bytecode: what an app compiles to as well.
                jvmTarget = "17"
                messageOutputStream = System.out
                useKsp2()
                configureKsp { symbolProcessorProviders += HttpApiProcessorProvider() }
            }
        val result = compilation.compile()
        val generated =
            compilation.kspSourcesDir
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .associate { it.name to it.readText() }
        return Compiled(result, generated)
    }

    private fun golden(
        name: String,
        actual: String,
    ) {
        val file = File(System.getProperty("goldenDir"), name)
        if (System.getProperty("updateGolden") == "true") {
            file.writeText(actual)
            return
        }
        if (!file.exists()) fail("no golden file ${file.path}; run with -PupdateGolden=true and review it")
        assertEquals(file.readText(), actual, "generated ${file.name} differs from its golden file")
    }

    private fun assertRejected(
        @Language("kotlin") source: String,
        vararg expected: String,
    ) {
        val c = compile("Api.kt" to source)
        assertEquals(KotlinCompilation.ExitCode.COMPILATION_ERROR, c.result.exitCode, c.result.messages)
        for (e in expected) assertTrue(c.result.messages.contains(e), "expected \"$e\" in:\n${c.result.messages}")
        assertTrue(c.generated.isEmpty(), "nothing is generated for a refused API: ${c.generated.keys}")
    }

    @Test
    fun ourAnnotationsGenerateTheGoldenClientAndItCompiles() {
        val c =
            compile(
                "UserApi.kt" to
                    """
                    package sample

                    import com.ditchoom.buffer.ReadBuffer
                    import com.ditchoom.http.ExperimentalHttpApi
                    import com.ditchoom.http.api.*
                    import com.ditchoom.outcome.Failure
                    import com.ditchoom.outcome.Outcome
                    import kotlinx.serialization.Serializable

                    @Serializable class User(val id: Long, val name: String)
                    @Serializable class NewUser(val name: String)
                    enum class Order { Asc, Desc }

                    @OptIn(ExperimentalHttpApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)
                    interface UserApi {
                        @Get("users/{id}")
                        suspend fun user(@Path id: Long): Outcome<User, Failure>

                        @Get("users")
                        suspend fun search(
                            @Query("q") text: String,
                            @Query tags: List<String>,
                            @Query order: Order,
                            @Query("page") page: Int?,
                            @Header("x-trace") trace: String,
                        ): Outcome<List<User>, Failure>

                        @Post("users")
                        @StaticHeader("accept", "application/json")
                        suspend fun create(@Body user: NewUser): Outcome<User, Failure>

                        @Replay(ReplayAs.Safe)
                        @Put("files/{path}")
                        suspend fun upload(@Path(encoding = Encoding.Raw) path: String, @Body content: ReadBuffer): Outcome<Unit, Failure>

                        @Options("dav/{name}")
                        suspend fun props(@Path name: String): Outcome<String, Failure>

                        @Delete("users/{id}")
                        suspend fun delete(@Path id: Long, @Header("idempotency-key") key: String): Outcome<Unit, Failure>
                    }
                    """.trimIndent(),
            )
        assertEquals(KotlinCompilation.ExitCode.OK, c.result.exitCode, c.result.messages)
        golden("UserApiClient.kt.txt", c.generated.getValue("UserApiClient.kt"))
        // A raw path value is written once, where its hole is.
        assertEquals(1, Regex("rawPath\\(path\\)").findAll(c.generated.getValue("UserApiClient.kt")).count())
    }

    @Test
    fun aReaderBlockLendsTheAnswerInTheGoldenClient() {
        val c =
            compile(
                "FeedApi.kt" to
                    """
                    package sample

                    import com.ditchoom.http.api.*
                    import com.ditchoom.http.client.CallTracking
                    import com.ditchoom.http.client.HttpResponse

                    @OptIn(com.ditchoom.http.ExperimentalHttpApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)
                    interface FeedApi {
                        @Get("export")
                        suspend fun <T> export(@Query since: Long, read: suspend HttpResponse.() -> T): HttpResult<T>

                        @Get("logs/{id}")
                        suspend fun <T> logs(@Path id: Long, read: suspend HttpResponse.() -> T): HttpResult<T>

                        @Get("photos/{id}")
                        suspend fun <T> photo(@Path id: Long, track: CallTracking, read: suspend HttpResponse.() -> T): HttpResult<T>

                        @Get("photos")
                        suspend fun photos(@Query page: Int, track: CallTracking = CallTracking.Default): HttpResult<String>
                    }
                    """.trimIndent(),
                "Use.kt" to
                    """
                    package sample

                    import com.ditchoom.http.api.HttpResult
                    import com.ditchoom.http.client.CallTracking
                    import com.ditchoom.http.client.HttpOrigin

                    @OptIn(com.ditchoom.http.ExperimentalHttpApi::class, com.ditchoom.io.ExperimentalIoApi::class)
                    // What an application writes: the block runs on a 2xx only, and reads the content in place.
                    suspend fun size(http: HttpOrigin): HttpResult<Int> = FeedApi(http).logs(7) { head.status.code }

                    @OptIn(com.ditchoom.http.ExperimentalHttpApi::class)
                    suspend fun page(http: HttpOrigin, show: (String) -> Unit): HttpResult<String> {
                        val track = CallTracking.Default.onState { call, state -> show("${'$'}state, ${'$'}{call.attempts}") }
                        FeedApi(http).photos(1).let { }
                        return FeedApi(http).photos(2, track)
                    }
                    """.trimIndent(),
            )
        assertEquals(KotlinCompilation.ExitCode.OK, c.result.exitCode, c.result.messages)
        golden("FeedApiClient.kt.txt", c.generated.getValue("FeedApiClient.kt"))
    }

    @Test
    fun aFlowCollectorContentHandlerIsRefusedWithTheWayToTheNewForm() =
        assertRejected(
            """
            package sample
            import com.ditchoom.outcome.Failure
            import com.ditchoom.outcome.Outcome
            import com.ditchoom.buffer.ReadBuffer
            import com.ditchoom.http.api.*
            import kotlinx.coroutines.flow.FlowCollector
            interface A { @Get("a") suspend fun a(each: FlowCollector<ReadBuffer>): Outcome<Unit, Failure> }
            """.trimIndent(),
            "a FlowCollector content handler is gone: take `read: suspend HttpResponse.() -> T` and return HttpResult<T>",
        )

    @Test
    fun aReaderThatDoesNotReturnItsAnswerInAResultIsRefused() =
        assertRejected(
            """
            package sample
            import com.ditchoom.outcome.Failure
            import com.ditchoom.outcome.Outcome
            import com.ditchoom.http.api.*
            import com.ditchoom.http.client.HttpResponse
            interface A { @Get("a") suspend fun <T> a(read: suspend HttpResponse.() -> T): Outcome<String, Failure> }
            """.trimIndent(),
            "a reads its answer in read: it is `fun <T> ...(read: suspend HttpResponse.() -> T): HttpResult<T>`",
        )

    @Test
    fun twoTrackingsOrOneThatMayBeNullAreRefused() =
        assertRejected(
            """
            package sample
            import com.ditchoom.http.api.*
            import com.ditchoom.http.client.CallTracking
            import com.ditchoom.outcome.Failure
            import com.ditchoom.outcome.Outcome
            interface A {
                @Get("a") suspend fun a(one: CallTracking, two: CallTracking): Outcome<String, Failure>
                @Get("b") suspend fun b(track: CallTracking?): Outcome<String, Failure>
            }
            """.trimIndent(),
            "only one CallTracking per method",
            "a CallTracking cannot be null",
        )

    @Test
    fun twoReadersOrAReadHeadAreRefused() =
        assertRejected(
            """
            package sample
            import com.ditchoom.http.api.*
            import com.ditchoom.http.client.HttpResponse
            interface A {
                @Get("a") suspend fun <T> a(one: suspend HttpResponse.() -> T, two: suspend HttpResponse.() -> T): HttpResult<T>
                @Head("b") suspend fun <T> b(read: suspend HttpResponse.() -> T): HttpResult<T>
            }
            """.trimIndent(),
            "only one `suspend HttpResponse.() -> T` reader per method",
            "a HEAD response has no content to read",
        )

    @Test
    fun aHoleWithoutAPathParameterIsRefused() =
        assertRejected(
            """
            package sample
            import com.ditchoom.outcome.Failure
            import com.ditchoom.outcome.Outcome
            import com.ditchoom.http.api.*
            interface A { @Get("a/{id}") suspend fun a(): Outcome<String, Failure> }
            """.trimIndent(),
            "{id} in the path has no @Path parameter",
        )

    @Test
    fun aPathParameterWithoutAHoleIsRefused() =
        assertRejected(
            """
            package sample
            import com.ditchoom.outcome.Failure
            import com.ditchoom.outcome.Outcome
            import com.ditchoom.http.api.*
            interface A { @Get("a") suspend fun a(@Path id: Long): Outcome<String, Failure> }
            """.trimIndent(),
            "@Path(\"id\") has no {id} in the path",
        )

    @Test
    fun aBlockingFunctionIsRefused() =
        assertRejected(
            """
            package sample
            import com.ditchoom.outcome.Failure
            import com.ditchoom.outcome.Outcome
            import com.ditchoom.http.api.*
            interface A { @Get("a") fun a(): Outcome<String, Failure> }
            """.trimIndent(),
            "must be a suspend function",
        )

    @Test
    fun aFunctionWithoutAMethodIsRefused() =
        assertRejected(
            """
            package sample
            import com.ditchoom.outcome.Failure
            import com.ditchoom.outcome.Outcome
            import com.ditchoom.http.api.*
            interface A {
                @Get("a") suspend fun a(): Outcome<String, Failure>
                suspend fun b(): Outcome<String, Failure>
            }
            """.trimIndent(),
            "b has no HTTP method annotation",
        )

    @Test
    fun aBodyOnAGetIsRefused() =
        assertRejected(
            """
            package sample
            import com.ditchoom.outcome.Failure
            import com.ditchoom.outcome.Outcome
            import com.ditchoom.http.api.*
            interface A { @Get("a") suspend fun a(@Body b: String): Outcome<String, Failure> }
            """.trimIndent(),
            "a GET request has no body",
        )

    @Test
    fun aTypeWithoutACodecIsRefused() =
        assertRejected(
            """
            package sample
            import com.ditchoom.outcome.Failure
            import com.ditchoom.outcome.Outcome
            import com.ditchoom.http.api.*
            class Plain(val x: Int)
            interface A { @Get("a") suspend fun a(): Outcome<Plain, Failure> }
            """.trimIndent(),
            "no codec for sample.Plain",
        )

    @Test
    fun aNullableReturnIsRefused() =
        assertRejected(
            """
            package sample
            import com.ditchoom.outcome.Failure
            import com.ditchoom.outcome.Outcome
            import com.ditchoom.http.api.*
            interface A { @Get("a") suspend fun a(): Outcome<String?, Failure> }
            """.trimIndent(),
            "returns a nullable type",
        )

    @Test
    fun aMethodThatDoesNotAnswerAnOutcomeIsRefused() =
        assertRejected(
            """
            package sample
            import com.ditchoom.http.api.*
            interface A {
                @Get("a") suspend fun a(): String
                @Get("b") suspend fun b()
            }
            """.trimIndent(),
            "a returns String: a generated method returns Outcome<String, Failure>",
            "b returns Unit: a generated method returns Outcome<Unit, Failure>",
        )

    @Test
    fun aReservedFieldIsRefused() =
        assertRejected(
            """
            package sample
            import com.ditchoom.outcome.Failure
            import com.ditchoom.outcome.Outcome
            import com.ditchoom.http.api.*
            interface A {
                @StaticHeader("Content-Length", "3")
                @Get("a") suspend fun a(@Header("Host") host: String): Outcome<String, Failure>
            }
            """.trimIndent(),
            "\"Host\" is a field the connection writes itself",
            "\"Content-Length\" is a field the connection writes itself",
        )

    @Test
    fun anAbsoluteUrlIsRefused() =
        assertRejected(
            """
            package sample
            import com.ditchoom.outcome.Failure
            import com.ditchoom.outcome.Outcome
            import com.ditchoom.http.api.*
            interface A { @Get("https://example.com/a") suspend fun a(): Outcome<String, Failure> }
            """.trimIndent(),
            "a path is relative to the client's origin",
        )

    @Test
    fun aBadTargetCharacterIsRefused() =
        assertRejected(
            """
            package sample
            import com.ditchoom.outcome.Failure
            import com.ditchoom.outcome.Outcome
            import com.ditchoom.http.api.*
            interface A { @Get("a b") suspend fun a(): Outcome<String, Failure> }
            """.trimIndent(),
            "cannot appear in a request target",
        )

    @Test
    fun anUnsupportedValueTypeIsRefused() =
        assertRejected(
            """
            package sample
            import com.ditchoom.outcome.Failure
            import com.ditchoom.outcome.Outcome
            import com.ditchoom.http.api.*
            class Id(val v: Long)
            interface A { @Get("a") suspend fun a(@Query id: Id): Outcome<String, Failure> }
            """.trimIndent(),
            "sample.Id cannot be written as a path, query or field value",
        )

    @Test
    fun aForeignReturnTypeIsRefused() {
        val c =
            compile(
                "Call.kt" to "package retrofit2\ninterface Call<T>\ninterface Response<T>",
                "A.kt" to
                    """
                    package sample
                    import com.ditchoom.http.api.*
                    import kotlinx.coroutines.Deferred
                    import kotlinx.coroutines.flow.Flow
                    import retrofit2.Call
                    import retrofit2.Response
                    interface A {
                        @Get("a") suspend fun a(): Call<String>
                        @Get("b") suspend fun b(): Flow<String>
                        @Get("c") suspend fun c(): Deferred<String>
                        @Get("d") suspend fun d(): Response<String>
                    }
                    """.trimIndent(),
            )
        assertEquals(KotlinCompilation.ExitCode.COMPILATION_ERROR, c.result.exitCode, c.result.messages)
        for (e in listOf("a returns Call<T>", "b returns Flow<T>", "c returns Deferred<T>", "d returns Response<T>")) {
            assertTrue(c.result.messages.contains(e), "expected \"$e\" in:\n${c.result.messages}")
        }
    }

    @Test
    fun anAnnotationOfAnotherLibraryIsNotRead() =
        assertRejected(
            """
            package sample
            import com.ditchoom.http.api.Get
            import com.ditchoom.outcome.Failure
            import com.ditchoom.outcome.Outcome
            annotation class Query(val value: String = "")
            interface A { @Get("a") suspend fun a(@Query("q") q: String): Outcome<String, Failure> }
            """.trimIndent(),
            "q has no @Path, @Query, @Header or @Body",
        )

    @Test
    fun twoMethodAnnotationsAreRefused() =
        assertRejected(
            """
            package sample
            import com.ditchoom.outcome.Failure
            import com.ditchoom.outcome.Outcome
            import com.ditchoom.http.api.*
            interface A { @Get("a") @Post("a") suspend fun a(): Outcome<String, Failure> }
            """.trimIndent(),
            "has 2 HTTP method annotations",
        )

    @Test
    fun theAnyMethodAnnotationIsGone() =
        assertRejected(
            """
            package sample
            import com.ditchoom.outcome.Failure
            import com.ditchoom.outcome.Outcome
            import com.ditchoom.http.api.*
            interface A { @HTTP("PROPFIND", "a") suspend fun a(): Outcome<String, Failure> }
            """.trimIndent(),
            "Unresolved reference 'HTTP'",
        )

    @Test
    fun theUpperCaseMethodAnnotationsAreGone() =
        assertRejected(
            """
            package sample
            import com.ditchoom.outcome.Failure
            import com.ditchoom.outcome.Outcome
            import com.ditchoom.http.api.*
            interface A { @GET("a") suspend fun a(): Outcome<String, Failure> }
            """.trimIndent(),
            "Unresolved reference 'GET'",
        )

    @Test
    fun namedAndRawStatusCodesAreAccepted() {
        val c =
            compile(
                "Refused.kt" to
                    """
                    @file:OptIn(com.ditchoom.http.ExperimentalHttpApi::class)
                    package sample
                    import com.ditchoom.http.api.*
                    sealed interface RoomRefused {
                        @StatusCode(NotFound) data object NoSuchRoom : RoomRefused
                        @StatusCode(Forbidden) data object Banned : RoomRefused
                        @StatusCode(499) data object Gone : RoomRefused
                        @StatusCode(599) data object Last : RoomRefused
                    }
                    """.trimIndent(),
            )
        assertEquals(KotlinCompilation.ExitCode.OK, c.result.exitCode, c.result.messages)
    }

    @Test
    fun aStatusCodeBelow400IsRefusedAtItsLine() =
        assertRejected(
            """
            @file:OptIn(com.ditchoom.http.ExperimentalHttpApi::class)
            package sample
            import com.ditchoom.http.api.*
            sealed interface E {
                @StatusCode(200) data object Fine : E
            }
            """.trimIndent(),
            "@StatusCode(200): use 400 to 599",
            "Api.kt:5",
        )

    @Test
    fun aStatusCodeAbove599IsRefused() =
        assertRejected(
            """
            @file:OptIn(com.ditchoom.http.ExperimentalHttpApi::class)
            package sample
            import com.ditchoom.http.api.*
            sealed interface E {
                @StatusCode(600) data object Big : E
            }
            """.trimIndent(),
            "@StatusCode(600): use 400 to 599",
        )

    @Test
    fun twoCasesWithOneCodeAreRefused() =
        assertRejected(
            """
            @file:OptIn(com.ditchoom.http.ExperimentalHttpApi::class)
            package sample
            import com.ditchoom.http.api.*
            sealed interface RoomRefused {
                @StatusCode(NotFound) data object NoSuchRoom : RoomRefused
                @StatusCode(404) data object Missing : RoomRefused
            }
            """.trimIndent(),
            "404 is used twice in RoomRefused: NoSuchRoom and Missing",
            "Api.kt:6",
        )

    @Test
    fun aCaseWithoutACodeNextToCasesWithOneIsRefused() =
        assertRejected(
            """
            @file:OptIn(com.ditchoom.http.ExperimentalHttpApi::class)
            package sample
            import com.ditchoom.http.api.*
            sealed interface RoomRefused {
                @StatusCode(NotFound) data object NoSuchRoom : RoomRefused
                data object Busy : RoomRefused
            }
            """.trimIndent(),
            "Busy has no @StatusCode",
            "Api.kt:6",
        )

    @Test
    fun resultReturnsGenerateAClientThatCompiles() {
        val c =
            compile(
                "Rooms.kt" to
                    """
                    @file:OptIn(com.ditchoom.http.ExperimentalHttpApi::class)
                    package sample
                    import com.ditchoom.http.api.*
                    sealed interface RoomRefused {
                        @StatusCode(NotFound) object NoSuchRoom : RoomRefused
                        @StatusCode(499) object Gone : RoomRefused
                    }
                    interface RoomApi {
                        @Get("rooms") suspend fun first(): HttpResult<String>
                        @Get("rooms/{id}") suspend fun room(@Path id: Long): HttpResultOr<String, RoomRefused>
                        @Head("rooms") suspend fun probe(): HttpResult<Unit>
                    }
                    """.trimIndent(),
            )
        assertEquals(KotlinCompilation.ExitCode.OK, c.result.exitCode, c.result.messages)
        val code = c.generated.getValue("RoomApiClient.kt")
        assertTrue(code.contains(".readResult("), code)
        assertTrue(code.contains(".readResultOr("), code)
        assertTrue(
            code.contains("404 to DeclaredStatus.Fixed(RoomRefused.NoSuchRoom)") &&
                code.contains("499 to DeclaredStatus.Fixed(RoomRefused.Gone)"),
            code,
        )
    }

    @Test
    fun anErrorTypeCaseWithoutACodeIsRefusedAtTheMethod() =
        assertRejected(
            """
            @file:OptIn(com.ditchoom.http.ExperimentalHttpApi::class)
            package sample
            import com.ditchoom.http.api.*
            sealed interface E {
                @StatusCode(NotFound) object A : E
                object B : E
            }
            interface Api { @Get("a") suspend fun a(): HttpResultOr<String, E> }
            """.trimIndent(),
            "B has no @StatusCode",
        )

    @Test
    fun anErrorTypeThatIsNotSealedIsRefused() =
        assertRejected(
            """
            @file:OptIn(com.ditchoom.http.ExperimentalHttpApi::class)
            package sample
            import com.ditchoom.http.api.*
            class E
            interface Api { @Get("a") suspend fun a(): HttpResultOr<String, E> }
            """.trimIndent(),
            "E is the error type of a: it must be a sealed type",
        )

    @Test
    fun aStatusCaseThatIsAClassIsReadFromTheContentLikeAnyOtherType() {
        val c =
            compile(
                "Names.kt" to
                    """
                    @file:OptIn(com.ditchoom.http.ExperimentalHttpApi::class)
                    package sample
                    import com.ditchoom.http.api.*
                    import kotlinx.serialization.Serializable
                    sealed interface NameRefused {
                        @StatusCode(Conflict) @Serializable class NameTaken(val name: String) : NameRefused
                        @StatusCode(NotFound) object NoName : NameRefused
                        @StatusCode(UnprocessableContent) @Serializable sealed interface Invalid : NameRefused {
                            @Serializable class TooLong(val max: Int) : Invalid
                            @Serializable object Empty : Invalid
                        }
                    }
                    interface NameApi {
                        @Get("names/{id}") suspend fun name(@Path id: Long): HttpResultOr<String, NameRefused>
                    }
                    """.trimIndent(),
            )
        assertEquals(KotlinCompilation.ExitCode.OK, c.result.exitCode, c.result.messages)
        val code = c.generated.getValue("NameApiClient.kt")
        assertTrue(code.contains("409 to DeclaredStatus.Decoded(decoder"), code)
        assertTrue(code.contains("422 to DeclaredStatus.Decoded(decoder"), code)
        assertTrue(code.contains("404 to DeclaredStatus.Fixed(NameRefused.NoName)"), code)
        assertTrue(code.contains("serializer<NameRefused.NameTaken>()") && code.contains("serializer<NameRefused.Invalid>()"), code)
    }

    @Test
    fun aStatusCaseWithoutACodecIsRefusedAtTheCase() =
        assertRejected(
            """
            @file:OptIn(com.ditchoom.http.ExperimentalHttpApi::class)
            package sample
            import com.ditchoom.http.api.*
            sealed interface E {
                @StatusCode(NotFound) class A(val why: String) : E
            }
            interface Api { @Get("a") suspend fun a(): HttpResultOr<String, E> }
            """.trimIndent(),
            "no codec for sample.E.A",
            "Api.kt:5",
        )
}
