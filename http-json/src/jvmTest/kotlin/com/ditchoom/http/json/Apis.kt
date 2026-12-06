package com.ditchoom.http.json

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.api.Body
import com.ditchoom.http.api.GET
import com.ditchoom.http.api.Header
import com.ditchoom.http.api.POST
import com.ditchoom.http.api.Path
import com.ditchoom.http.api.Query
import com.ditchoom.http.api.StaticHeader
import com.ditchoom.http.client.HttpResult
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.serialization.Serializable

@Serializable
class Item(
    val id: Long,
    val name: String,
)

@Serializable
class NewItem(
    val name: String,
)

/** The API the generated client is tested through: KSP writes `fun ItemApi(http, json)` for it. */
interface ItemApi {
    @GET("items/{id}")
    suspend fun item(
        @Path id: Long,
    ): Item

    @GET("items/{id}")
    suspend fun itemResult(
        @Path id: Long,
    ): HttpResult<Item>

    @GET("search")
    suspend fun search(
        @Query("q") text: String,
        @Query tag: List<String>,
        @Header("x-trace") trace: String,
    ): String

    @POST("items")
    @StaticHeader("accept", "application/json")
    suspend fun create(
        @Body item: NewItem,
    ): HttpResult<Item>

    @GET("ping")
    suspend fun ping()

    /** The content streamed to [each], piece by piece. */
    @GET("export")
    suspend fun export(
        @Query("size") size: Int,
        each: FlowCollector<ReadBuffer>,
    ): HttpResult<Unit>
}
