package com.ditchoom.http.json

import com.ditchoom.http.api.Body
import com.ditchoom.http.api.Conflict
import com.ditchoom.http.api.Get
import com.ditchoom.http.api.Header
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.api.HttpResultOr
import com.ditchoom.http.api.NotFound
import com.ditchoom.http.api.Path
import com.ditchoom.http.api.Post
import com.ditchoom.http.api.Query
import com.ditchoom.http.api.StaticHeader
import com.ditchoom.http.api.StatusCode
import com.ditchoom.http.api.UnprocessableContent
import com.ditchoom.http.api.WithHead
import com.ditchoom.http.client.CallTracking
import com.ditchoom.http.client.HttpResponse
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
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
    @Get("items/{id}")
    suspend fun item(
        @Path id: Long,
    ): Outcome<Item, Failure>

    @Get("search")
    suspend fun search(
        @Query("q") text: String,
        @Query tag: List<String>,
        @Header("x-trace") trace: String,
    ): Outcome<String, Failure>

    @Post("items")
    @StaticHeader("accept", "application/json")
    suspend fun create(
        @Body item: NewItem,
    ): Outcome<Item, Failure>

    @Get("ping")
    suspend fun ping(): Outcome<Unit, Failure>

    /** What the allocation gate measures: the block a 2xx is lent to, and nothing read. */
    @Get("lent")
    suspend fun <T> lent(read: suspend HttpResponse.() -> T): HttpResult<T>

    /** The content, read in place by [read] as it comes: the block runs on a 2xx only. */
    @Get("export")
    suspend fun <T> export(
        @Query("size") size: Int,
        read: suspend HttpResponse.() -> T,
    ): HttpResult<T>
}

/** The statuses `ResultApi.itemOr` declares. */
sealed interface ItemRefused {
    @StatusCode(NotFound)
    object NoItem : ItemRefused

    @StatusCode(Conflict)
    object Taken : ItemRefused

    @StatusCode(499)
    object Gone : ItemRefused
}

/** The same calls answered as results: every status is a case. */
interface ResultApi {
    @Get("items/{id}")
    suspend fun item(
        @Path id: Long,
    ): HttpResult<Item>

    @Get("items/{id}")
    suspend fun itemOr(
        @Path id: Long,
    ): HttpResultOr<Item, ItemRefused>

    /** As [itemOr], and [track] is told what the call does. */
    @Get("items/{id}")
    suspend fun followed(
        @Path id: Long,
        track: CallTracking = CallTracking.Default,
    ): HttpResultOr<Item, ItemRefused>

    @Get("ping")
    suspend fun ping(): HttpResult<Unit>

    /** The success also holds the head of the response. */
    @Get("items/{id}")
    suspend fun itemWithHead(
        @Path id: Long,
    ): HttpResult<WithHead<Item>>
}

/** Declared errors that are read from the content: a class, an object (content ignored) and a sealed type under one status. */
sealed interface NameRefused {
    @StatusCode(Conflict)
    @Serializable
    class NameTaken(
        val name: String,
    ) : NameRefused

    @StatusCode(NotFound)
    object NoName : NameRefused

    @StatusCode(UnprocessableContent)
    @Serializable
    sealed interface Invalid : NameRefused {
        @Serializable
        class TooLong(
            val max: Int,
        ) : Invalid

        @Serializable
        object Empty : Invalid
    }
}

interface NameApi {
    @Get("names/{id}")
    suspend fun name(
        @Path id: Long,
    ): HttpResultOr<Item, NameRefused>
}
