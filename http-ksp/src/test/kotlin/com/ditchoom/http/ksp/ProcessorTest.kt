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
                    import com.ditchoom.http.client.HttpResult
                    import kotlinx.serialization.Serializable

                    @Serializable class User(val id: Long, val name: String)
                    @Serializable class NewUser(val name: String)
                    enum class Order { Asc, Desc }

                    @OptIn(ExperimentalHttpApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)
                    interface UserApi {
                        @GET("users/{id}")
                        suspend fun user(@Path id: Long): User

                        @GET("users")
                        suspend fun search(
                            @Query("q") text: String,
                            @Query tags: List<String>,
                            @Query order: Order,
                            @Query("page") page: Int?,
                            @Header("x-trace") trace: String,
                        ): HttpResult<List<User>>

                        @POST("users")
                        @StaticHeader("accept", "application/json")
                        suspend fun create(@Body user: NewUser): HttpResult<User>

                        @Replay(ReplayAs.Safe)
                        @PUT("files/{path}")
                        suspend fun upload(@Path(encoding = Encoding.Raw) path: String, @Body content: ReadBuffer): Unit

                        @HTTP("PROPFIND", "dav/{name}")
                        suspend fun props(@Path name: String): String

                        @DELETE("users/{id}")
                        suspend fun delete(@Path id: Long, @Header("idempotency-key") key: String): HttpResult<Unit>
                    }
                    """.trimIndent(),
            )
        assertEquals(KotlinCompilation.ExitCode.OK, c.result.exitCode, c.result.messages)
        golden("UserApiClient.kt.txt", c.generated.getValue("UserApiClient.kt"))
    }

    @Test
    fun retrofitAnnotationsAreReadAsOurs() {
        val c =
            compile(
                "Retrofit.kt" to RETROFIT_STUBS,
                "GitHubApi.kt" to
                    """
                    package sample

                    import retrofit2.http.*

                    interface GitHubApi {
                        @Headers("Accept: application/vnd.github+json")
                        @GET("repos/{owner}/{repo}/readme")
                        suspend fun readme(@Path("owner") owner: String, @Path("repo") repo: String, @Query("ref") ref: String?): String
                    }
                    """.trimIndent(),
            )
        assertEquals(KotlinCompilation.ExitCode.OK, c.result.exitCode, c.result.messages)
        golden("GitHubApiClient.kt.txt", c.generated.getValue("GitHubApiClient.kt"))
    }

    @Test
    fun ktorfitAnnotationsAreReadAsOurs() {
        val c =
            compile(
                "Ktorfit.kt" to KTORFIT_STUBS,
                "NoteApi.kt" to
                    """
                    package sample

                    import de.jensklingenberg.ktorfit.http.*

                    interface NoteApi {
                        @POST("notes/{id}")
                        suspend fun save(@Path("id") id: Long, @Body text: String): String
                    }
                    """.trimIndent(),
            )
        assertEquals(KotlinCompilation.ExitCode.OK, c.result.exitCode, c.result.messages)
        assertTrue(c.generated.getValue("NoteApiClient.kt").contains("call.segment(id)"))
    }

    @Test
    fun aFlowCollectorParameterStreamsTheContentInTheGoldenClient() {
        val c =
            compile(
                "FeedApi.kt" to
                    """
                    package sample

                    import com.ditchoom.buffer.ReadBuffer
                    import com.ditchoom.http.api.*
                    import com.ditchoom.http.client.HttpResult
                    import kotlinx.coroutines.flow.FlowCollector

                    @OptIn(com.ditchoom.http.ExperimentalHttpApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)
                    interface FeedApi {
                        @GET("export")
                        suspend fun export(@Query since: Long, each: FlowCollector<ReadBuffer>): HttpResult<Unit>

                        @GET("logs/{id}")
                        suspend fun logs(@Path id: Long, each: FlowCollector<ReadBuffer>)
                    }
                    """.trimIndent(),
                "Use.kt" to
                    """
                    package sample

                    import com.ditchoom.http.client.Http

                    @OptIn(com.ditchoom.http.ExperimentalHttpApi::class)
                    // What an application writes: the handler is a trailing lambda, each piece valid inside it.
                    suspend fun copy(http: Http, into: MutableList<Int>) {
                        FeedApi(http).logs(7) { chunk -> into.add(chunk.remaining()) }
                    }
                    """.trimIndent(),
            )
        assertEquals(KotlinCompilation.ExitCode.OK, c.result.exitCode, c.result.messages)
        golden("FeedApiClient.kt.txt", c.generated.getValue("FeedApiClient.kt"))
    }

    @Test
    fun aStreamedMethodReturningAValueIsRefused() =
        assertRejected(
            """
            package sample
            import com.ditchoom.buffer.ReadBuffer
            import com.ditchoom.http.api.*
            import kotlinx.coroutines.flow.FlowCollector
            interface A { @GET("a") suspend fun a(each: FlowCollector<ReadBuffer>): String }
            """.trimIndent(),
            "a streams its content to each: it returns Unit or HttpResult<Unit>",
        )

    @Test
    fun aHandlerOfAnotherTypeIsRefused() =
        assertRejected(
            """
            package sample
            import com.ditchoom.http.api.*
            import kotlinx.coroutines.flow.FlowCollector
            interface A { @GET("a") suspend fun a(each: FlowCollector<String>) }
            """.trimIndent(),
            "a content handler is a FlowCollector<ReadBuffer>",
        )

    @Test
    fun twoHandlersOrAStreamedHeadAreRefused() =
        assertRejected(
            """
            package sample
            import com.ditchoom.buffer.ReadBuffer
            import com.ditchoom.http.api.*
            import kotlinx.coroutines.flow.FlowCollector
            interface A {
                @GET("a") suspend fun a(one: FlowCollector<ReadBuffer>, two: FlowCollector<ReadBuffer>)
                @HEAD("b") suspend fun b(each: FlowCollector<ReadBuffer>)
            }
            """.trimIndent(),
            "only one FlowCollector<ReadBuffer> per method",
            "a HEAD response has no content to stream",
        )

    @Test
    fun retrofitStreamingPointsAtAHandlerParameter() {
        val c =
            compile(
                "Retrofit.kt" to RETROFIT_STUBS,
                "A.kt" to
                    """
                    package sample
                    import retrofit2.http.*
                    interface A { @Streaming @GET("a") suspend fun a(): String }
                    """.trimIndent(),
            )
        assertEquals(KotlinCompilation.ExitCode.COMPILATION_ERROR, c.result.exitCode)
        assertTrue(c.result.messages.contains("@Streaming: take the content as a FlowCollector<ReadBuffer> parameter"), c.result.messages)
    }

    @Test
    fun aHoleWithoutAPathParameterIsRefused() =
        assertRejected(
            """
            package sample
            import com.ditchoom.http.api.*
            interface A { @GET("a/{id}") suspend fun a(): String }
            """.trimIndent(),
            "{id} in the path has no @Path parameter",
        )

    @Test
    fun aPathParameterWithoutAHoleIsRefused() =
        assertRejected(
            """
            package sample
            import com.ditchoom.http.api.*
            interface A { @GET("a") suspend fun a(@Path id: Long): String }
            """.trimIndent(),
            "@Path(\"id\") has no {id} in the path",
        )

    @Test
    fun aBlockingFunctionIsRefused() =
        assertRejected(
            """
            package sample
            import com.ditchoom.http.api.*
            interface A { @GET("a") fun a(): String }
            """.trimIndent(),
            "must be a suspend function",
        )

    @Test
    fun aFunctionWithoutAMethodIsRefused() =
        assertRejected(
            """
            package sample
            import com.ditchoom.http.api.*
            interface A {
                @GET("a") suspend fun a(): String
                suspend fun b(): String
            }
            """.trimIndent(),
            "b has no HTTP method annotation",
        )

    @Test
    fun aBodyOnAGetIsRefused() =
        assertRejected(
            """
            package sample
            import com.ditchoom.http.api.*
            interface A { @GET("a") suspend fun a(@Body b: String): String }
            """.trimIndent(),
            "a GET request has no body",
        )

    @Test
    fun aTypeWithoutACodecIsRefused() =
        assertRejected(
            """
            package sample
            import com.ditchoom.http.api.*
            class Plain(val x: Int)
            interface A { @GET("a") suspend fun a(): Plain }
            """.trimIndent(),
            "no codec for sample.Plain",
        )

    @Test
    fun aNullableReturnIsRefused() =
        assertRejected(
            """
            package sample
            import com.ditchoom.http.api.*
            interface A { @GET("a") suspend fun a(): String? }
            """.trimIndent(),
            "returns a nullable type",
        )

    @Test
    fun aReservedFieldIsRefused() =
        assertRejected(
            """
            package sample
            import com.ditchoom.http.api.*
            interface A {
                @StaticHeader("Content-Length", "3")
                @GET("a") suspend fun a(@Header("Host") host: String): String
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
            import com.ditchoom.http.api.*
            interface A { @GET("https://example.com/a") suspend fun a(): String }
            """.trimIndent(),
            "a path is relative to the client's origin",
        )

    @Test
    fun aBadTargetCharacterIsRefused() =
        assertRejected(
            """
            package sample
            import com.ditchoom.http.api.*
            interface A { @GET("a b") suspend fun a(): String }
            """.trimIndent(),
            "cannot appear in a request target",
        )

    @Test
    fun anUnsupportedValueTypeIsRefused() =
        assertRejected(
            """
            package sample
            import com.ditchoom.http.api.*
            class Id(val v: Long)
            interface A { @GET("a") suspend fun a(@Query id: Id): String }
            """.trimIndent(),
            "sample.Id cannot be written as a path, query or field value",
        )

    @Test
    fun retrofitShapesWithoutAnEquivalentAreRefused() {
        val c =
            compile(
                "Retrofit.kt" to RETROFIT_STUBS,
                "Call.kt" to "package retrofit2\ninterface Call<T>",
                "A.kt" to
                    """
                    package sample
                    import retrofit2.http.*
                    interface A {
                        @FormUrlEncoded @POST("a") suspend fun a(@Query("x") x: String): String
                        @GET("b") fun b(): retrofit2.Call<String>
                        @GET("c") suspend fun c(@QueryMap q: Map<String, String>): String
                    }
                    """.trimIndent(),
            )
        assertEquals(KotlinCompilation.ExitCode.COMPILATION_ERROR, c.result.exitCode)
        val m = c.result.messages
        assertTrue(m.contains("@FormUrlEncoded has no equivalent"), m)
        assertTrue(m.contains("b must be a suspend function") || m.contains("returns Call<T>"), m)
        assertTrue(m.contains("q has no @Path, @Query, @Header or @Body"), m)
    }

    @Test
    fun twoMethodAnnotationsAreRefused() =
        assertRejected(
            """
            package sample
            import com.ditchoom.http.api.*
            interface A { @GET("a") @POST("a") suspend fun a(): String }
            """.trimIndent(),
            "has 2 HTTP method annotations",
        )

    private companion object {
        /** Retrofit's annotations, by qualified name: the processor never links Retrofit itself. */
        val RETROFIT_STUBS =
            """
            package retrofit2.http
            annotation class GET(val value: String = "")
            annotation class POST(val value: String = "")
            annotation class Path(val value: String, val encoded: Boolean = false)
            annotation class Query(val value: String, val encoded: Boolean = false)
            annotation class QueryMap(val encoded: Boolean = false)
            annotation class Header(val value: String)
            annotation class Headers(vararg val value: String)
            annotation class Body
            annotation class FormUrlEncoded
            annotation class Streaming
            """.trimIndent()

        val KTORFIT_STUBS =
            """
            package de.jensklingenberg.ktorfit.http
            annotation class POST(val value: String = "")
            annotation class Path(val value: String = "", val encoded: Boolean = false)
            annotation class Body
            """.trimIndent()
    }
}
