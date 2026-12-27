---
sidebar_position: 2
title: Generated APIs
---

# Generated APIs

Write the calls of a service as an interface. The compiler plugin (KSP) writes the code that makes them. A mistake in the interface, such as a
path with a hole and no parameter for it, or a type that JSON cannot read, is an error of your build.

## Set up

```kotlin skip="a build script"
plugins {
    id("com.google.devtools.ksp")
    kotlin("plugin.serialization") // for JSON
}

dependencies {
    implementation("com.ditchoom:http")
    implementation("com.ditchoom:http-json")
    ksp("com.ditchoom:http-ksp")
}
```

## The interface

```kotlin
import com.ditchoom.http.api.Body
import com.ditchoom.http.api.Get
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.api.HttpResultOr
import com.ditchoom.http.api.Path
import com.ditchoom.http.api.Post
import com.ditchoom.http.api.Query
import com.ditchoom.http.api.StatusCode
import com.ditchoom.http.api.StatusCodes
import kotlinx.serialization.Serializable

@Serializable
class Member(val id: Long, val name: String)

@Serializable
class NewMember(val name: String)

/** What this service says no with. */
sealed interface MemberRefused {
    @StatusCode(StatusCodes.NotFound)
    object NoSuchMember : MemberRefused

    @StatusCode(StatusCodes.Conflict)
    @Serializable
    class NameTaken(val suggestion: String) : MemberRefused
}

interface MemberApi {
    @Get("members/{id}")
    suspend fun member(@Path id: Long): HttpResultOr<Member, MemberRefused>

    @Get("members")
    suspend fun search(@Query name: String): HttpResult<List<Member>>

    @Post("members")
    suspend fun create(@Body member: NewMember): HttpResultOr<Member, MemberRefused>
}
```

A method answers an `HttpResult`, as the [client's own calls](./client.md#what-a-call-answers) do. With `HttpResultOr` the service's own
errors are cases of your type: an `object` for a status alone, a `@Serializable class` for one whose content says more.

## Using it

The plugin writes a function with the interface's name. It takes the server, and the `Json` to read with.

```kotlin given="http: HttpClient"
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.api.HttpResultOr
import com.ditchoom.http.api.Unsuccessful
import com.ditchoom.http.client.HttpClient
import kotlinx.serialization.json.Json

val members = MemberApi(http.at(Origin.Https("api.example.com")), Json)
when (val made = members.create(NewMember("Ada"))) {
    is HttpResult.Success -> println("number ${made.value.id}")
    is HttpResultOr.Refused ->
        when (val no = made.error) {
            MemberRefused.NoSuchMember -> println("no such member")
            is MemberRefused.NameTaken -> println("taken; ${no.suggestion} is free")
        }
    is Unsuccessful -> println("failed: $made")
}
```

Credentials, retries and interceptors belong to the server you give it (`http.at(...).step { ... }`): see
[One server with its own credentials](./client.md#one-server-with-its-own-credentials). How much of a failed answer is kept is the client's
setting (`HttpSettings.withEvidence`).

### Following a call

A method that has a parameter of the type `CallTracking` tells it [what the call does](./transfer-progress.md#what-a-call-is-doing). It needs no annotation, and with a default
value nobody has to pass it:

```kotlin
import com.ditchoom.http.api.Get
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.api.Path
import com.ditchoom.http.client.CallTracking

interface PhotoApi {
    @Get("photos/{id}")
    suspend fun photo(@Path id: Long, track: CallTracking = CallTracking.Default): HttpResult<String>
}

suspend fun load(photos: PhotoApi, id: Long, show: (String) -> Unit): HttpResult<String> =
    photos.photo(id, CallTracking.Default.onState { _, state -> show("$state") })
```

A method for a big answer takes a block: `suspend fun <T> export(read: suspend HttpResponse.() -> T): HttpResult<T>`. See
[Slow consumers](./slow-consumers.md).

In a test, a fake is your own class that implements the interface.
